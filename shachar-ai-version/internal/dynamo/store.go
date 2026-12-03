package dynamo

import (
	"bytes"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"time"

	bolt "go.etcd.io/bbolt"
)

var (
	valuesBucket = []byte("values")
	hintsBucket  = []byte("hints")
	metaBucket   = []byte("metadata")
	actorKey     = []byte("actor")
	membersKey   = []byte("membership")
)

type Hint struct {
	Key     string    `json:"key"`
	Target  string    `json:"target"`
	Version Version   `json:"version"`
	Since   time.Time `json:"since"`
}

type store struct {
	db    *bolt.DB
	actor string
}

func openStore(dir string) (*store, error) {
	if err := os.MkdirAll(dir, 0700); err != nil {
		return nil, err
	}
	db, err := bolt.Open(filepath.Join(dir, "node.db"), 0600, &bolt.Options{Timeout: time.Second})
	if err != nil {
		return nil, err
	}
	s := &store{db: db}
	err = db.Update(func(tx *bolt.Tx) error {
		for _, name := range [][]byte{valuesBucket, hintsBucket, metaBucket} {
			if _, err := tx.CreateBucketIfNotExists(name); err != nil {
				return err
			}
		}
		meta := tx.Bucket(metaBucket)
		s.actor = string(meta.Get(actorKey))
		if s.actor == "" {
			var random [16]byte
			if _, err := rand.Read(random[:]); err != nil {
				return err
			}
			s.actor = fmt.Sprintf("%x", random)
			return meta.Put(actorKey, []byte(s.actor))
		}
		return nil
	})
	if err != nil {
		db.Close()
		return nil, err
	}
	return s, nil
}

func (s *store) membership(initial Membership) (Membership, error) {
	m := initial
	err := s.db.Update(func(tx *bolt.Tx) error {
		meta := tx.Bucket(metaBucket)
		if raw := meta.Get(membersKey); raw != nil {
			return json.Unmarshal(raw, &m)
		}
		return putJSON(meta, membersKey, m)
	})
	return m, err
}

func (s *store) saveMembership(m Membership) error {
	return s.db.Update(func(tx *bolt.Tx) error {
		return putJSON(tx.Bucket(metaBucket), membersKey, m)
	})
}

func (s *store) newVersion(value []byte, clock Clock) (Version, error) {
	v := Version{Value: value, Clock: clock}
	err := s.db.Update(func(tx *bolt.Tx) error {
		meta := tx.Bucket(metaBucket)
		counter := max(meta.Sequence(), clock[s.actor])
		if counter >= ^uint64(0)-1 {
			return errors.New("version counter exhausted")
		}
		clock[s.actor] = counter + 1
		if !validClock(clock) {
			return errors.New("too many clock actors")
		}
		return meta.SetSequence(clock[s.actor])
	})
	return v, err
}

func putJSON(bucket *bolt.Bucket, key []byte, value any) error {
	encoded, err := json.Marshal(value)
	if err != nil {
		return err
	}
	return bucket.Put(key, encoded)
}

func readVersions(bucket *bolt.Bucket, key string) ([]Version, error) {
	var versions []Version
	raw := bucket.Get([]byte(key))
	if raw == nil {
		return versions, nil
	}
	return versions, json.Unmarshal(raw, &versions)
}

func (s *store) write(key string, versions []Version) error {
	return s.db.Update(func(tx *bolt.Tx) error {
		values := tx.Bucket(valuesBucket)
		actual, err := readVersions(values, key)
		if err != nil {
			return err
		}
		merged := mergeVersions(actual, versions)
		if len(actual) != 0 && digest(actual) == digest(merged) {
			return nil
		}
		return putJSON(values, []byte(key), merged)
	})
}

func hintID(h Hint) []byte {
	return []byte(h.Key + "\x00" + h.Target + "\x00" + digest(h.Version))
}

func (s *store) saveHint(h Hint) error {
	return s.db.Update(func(tx *bolt.Tx) error {
		hints := tx.Bucket(hintsBucket)
		id := hintID(h)
		if hints.Get(id) != nil {
			return nil
		}
		return putJSON(hints, id, h)
	})
}

func (s *store) deleteHint(h Hint) error {
	return s.db.Update(func(tx *bolt.Tx) error {
		return tx.Bucket(hintsBucket).Delete(hintID(h))
	})
}

func (s *store) read(key string) ([]Version, error) {
	var versions []Version
	err := s.db.View(func(tx *bolt.Tx) error {
		var err error
		versions, err = readVersions(tx.Bucket(valuesBucket), key)
		if err != nil {
			return err
		}
		prefix := []byte(key + "\x00")
		cursor := tx.Bucket(hintsBucket).Cursor()
		for id, raw := cursor.Seek(prefix); bytes.HasPrefix(id, prefix); id, raw = cursor.Next() {
			var h Hint
			if err := json.Unmarshal(raw, &h); err != nil {
				return err
			}
			versions = append(versions, h.Version)
		}
		return nil
	})
	return mergeVersions(versions), err
}

func (s *store) hints() ([]Hint, error) {
	hints := []Hint{}
	err := s.db.View(func(tx *bolt.Tx) error {
		return tx.Bucket(hintsBucket).ForEach(func(_, value []byte) error {
			var h Hint
			if err := json.Unmarshal(value, &h); err != nil {
				return err
			}
			hints = append(hints, h)
			return nil
		})
	})
	return hints, err
}

func (s *store) scan(visit func(string, []Version) error) error {
	return s.db.View(func(tx *bolt.Tx) error {
		return tx.Bucket(valuesBucket).ForEach(func(key, data []byte) error {
			var versions []Version
			if err := json.Unmarshal(data, &versions); err != nil {
				return err
			}
			return visit(string(key), versions)
		})
	})
}

func (s *store) counts() (keys, hints int, err error) {
	err = s.db.View(func(tx *bolt.Tx) error {
		keys = tx.Bucket(valuesBucket).Stats().KeyN
		hints = tx.Bucket(hintsBucket).Stats().KeyN
		return nil
	})
	return
}
