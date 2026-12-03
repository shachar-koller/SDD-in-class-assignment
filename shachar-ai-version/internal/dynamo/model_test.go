package dynamo

import (
	"bytes"
	"maps"
	"slices"
	"testing"
	"time"
)

func TestMergePreservesSiblingsAndDiscardsAncestors(t *testing.T) {
	original := Version{[]byte("original"), Clock{"a": 1}}
	first := Version{[]byte("first"), Clock{"a": 2}}
	second := Version{[]byte("second"), Clock{"a": 1, "b": 1}}
	merged := mergeVersions([]Version{original, first}, []Version{second, first})
	if len(merged) != 2 || digest(merged) != digest(mergeVersions([]Version{second, first, original})) {
		t.Fatalf("expected a deterministic sibling set, got %v", merged)
	}
	resolved := Version{[]byte("both"), Clock{"a": 2, "b": 1, "c": 1}}
	result := mergeVersions(merged, []Version{resolved})
	if len(result) != 1 || !maps.Equal(result[0].Clock, resolved.Clock) {
		t.Fatalf("resolution failed: %v", result)
	}
}

func TestRingIsDeterministicAndUsesDistinctPhysicalNodes(t *testing.T) {
	m := Membership{Epoch: 1, Members: map[string]Member{"a": {"http://a", true}, "b": {"http://b", true}, "c": {"http://c", false}}}
	t1, t2 := newTopology(m, 128), newTopology(m, 128)
	for _, key := range []string{"cart", "alpha", "omega", "a/b", "café"} {
		first, second := t1.preference(key, 3), t2.preference(key, 3)
		if !slices.Equal(first, second) || len(first) != 2 || first[0] == first[1] || slices.Contains(first, "c") {
			t.Fatalf("invalid ring lookup for %s: %v and %v", key, first, second)
		}
	}
}

func TestStoreReopensValuesHintsActorAndSequence(t *testing.T) {
	dir := t.TempDir()
	s, err := openStore(dir)
	if err != nil {
		t.Fatal(err)
	}
	first, err := s.newVersion([]byte{0, 8, 255}, Clock{})
	if err != nil {
		t.Fatal(err)
	}
	hint := Hint{"hinted", "b", first, time.Now()}
	if err = s.write("key", []Version{first}); err != nil {
		t.Fatal(err)
	}
	if err = s.saveHint(hint); err != nil {
		t.Fatal(err)
	}
	actor := s.actor
	if err = s.db.Close(); err != nil {
		t.Fatal(err)
	}
	s, err = openStore(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer s.db.Close()
	second, err := s.newVersion([]byte("second"), Clock{})
	if err != nil || s.actor != actor || second.Clock[actor] != first.Clock[actor]+1 {
		t.Fatalf("actor or clock did not survive restart: %v %v", second, err)
	}
	for _, key := range []string{"key", "hinted"} {
		got, err := s.read(key)
		if err != nil || len(got) != 1 || !bytes.Equal(got[0].Value, first.Value) {
			t.Fatalf("key %s did not survive restart: %v %v", key, got, err)
		}
	}
	if err = s.deleteHint(hint); err != nil {
		t.Fatal(err)
	}
	remaining, err := s.read(hint.Key)
	if err != nil || len(remaining) != 0 {
		t.Fatalf("handoff record was not removed: %v %v", remaining, err)
	}
}
