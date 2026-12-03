package dynamo

import (
	"crypto/sha256"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"regexp"
	"slices"
	"sort"
	"strings"
	"unicode"
	"unicode/utf8"
)

type Clock map[string]uint64

type Version struct {
	Value []byte `json:"value"`
	Clock Clock  `json:"clock"`
}

type Member struct {
	URL    string `json:"url"`
	Active bool   `json:"active"`
}

type Membership struct {
	Epoch   uint64            `json:"epoch"`
	Members map[string]Member `json:"members"`
}

type Token struct {
	Position string `json:"position"`
	Node     string `json:"node"`
}

type topology struct {
	Membership
	ring        []Token
	fingerprint string
}

var identifier = regexp.MustCompile(`^[a-zA-Z0-9_-]{1,64}$`)

func validKey(key string) bool {
	return len(key) > 0 && len(key) <= 256 && utf8.ValidString(key) &&
		strings.IndexFunc(key, unicode.IsControl) < 0
}

func validClock(clock Clock) bool {
	if len(clock) > 128 {
		return false
	}
	for actor, counter := range clock {
		if !identifier.MatchString(actor) || counter == 0 || counter == ^uint64(0) {
			return false
		}
	}
	return true
}

func mergeClock(into, from Clock) {
	for actor, counter := range from {
		into[actor] = max(into[actor], counter)
	}
}

func dominates(a, b Clock) bool {
	for actor, counter := range b {
		if a[actor] < counter {
			return false
		}
	}
	for actor, counter := range a {
		if counter > b[actor] {
			return true
		}
	}
	return false
}

func digest(value any) string {
	data, err := json.Marshal(value)
	if err != nil {
		panic(err) // Internal callers only use JSON-serializable types.
	}
	return fmt.Sprintf("%x", sha256.Sum256(data))
}

func mergeVersions(groups ...[]Version) []Version {
	unique := make(map[string]Version)
	for _, group := range groups {
		for _, version := range group {
			unique[digest(version)] = version
		}
	}
	ids := make([]string, 0, len(unique))
	for id, candidate := range unique {
		obsolete := false
		for _, other := range unique {
			if dominates(other.Clock, candidate.Clock) {
				obsolete = true
				break
			}
		}
		if !obsolete {
			ids = append(ids, id)
		}
	}
	slices.Sort(ids)
	versions := make([]Version, 0, len(ids))
	for _, id := range ids {
		versions = append(versions, unique[id])
	}
	return versions
}

func validateMembership(m Membership, replicas int) error {
	if m.Epoch == 0 || len(m.Members) == 0 || len(m.Members) > 64 {
		return errors.New("invalid membership epoch or size")
	}
	active := 0
	addresses := make(map[string]bool)
	for id, member := range m.Members {
		u, err := url.Parse(member.URL)
		if !identifier.MatchString(id) || err != nil || u.Scheme != "http" || u.Hostname() == "" ||
			u.User != nil || u.Path != "" || u.RawQuery != "" || u.Fragment != "" {
			return fmt.Errorf("invalid member %q or HTTP origin", id)
		}
		if addresses[member.URL] {
			return errors.New("each member must have a distinct origin")
		}
		addresses[member.URL] = true
		if member.Active {
			active++
		}
	}
	if active < replicas {
		return fmt.Errorf("membership must retain at least %d active nodes", replicas)
	}
	return nil
}

func newTopology(m Membership, virtualNodes int) *topology {
	t := &topology{Membership: m, fingerprint: digest(m)}
	for id, member := range m.Members {
		if !member.Active {
			continue
		}
		for i := 0; i < virtualNodes; i++ {
			t.ring = append(t.ring, Token{fmt.Sprintf("%x", sha256.Sum256([]byte(fmt.Sprintf("%s:%d", id, i)))), id})
		}
	}
	sort.Slice(t.ring, func(i, j int) bool { return t.ring[i].Position < t.ring[j].Position })
	return t
}

func (t *topology) preference(key string, limit int) []string {
	position := fmt.Sprintf("%x", sha256.Sum256([]byte(key)))
	start := sort.Search(len(t.ring), func(i int) bool { return t.ring[i].Position >= position })
	nodes := make([]string, 0, min(limit, len(t.Members)))
	seen := make(map[string]bool, cap(nodes))
	for i := 0; i < len(t.ring) && len(nodes) < limit; i++ {
		id := t.ring[(start+i)%len(t.ring)].Node
		if !seen[id] {
			seen[id] = true
			nodes = append(nodes, id)
		}
	}
	return nodes
}

const bucketCount = 64

func bucketFor(key string) int {
	sum := sha256.Sum256([]byte(key))
	return int(binary.BigEndian.Uint16(sum[:2])) % bucketCount
}
