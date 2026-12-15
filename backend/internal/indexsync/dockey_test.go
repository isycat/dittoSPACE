package indexsync

import (
	"context"
	"os"
	"testing"

	"cloud.google.com/go/firestore"
)

// The same id in two projects (moonshine and dittoCAD both have PERF-01) must
// give two item docs, in memory and in Firestore.
func TestSameIDTwoProjects(t *testing.T) {
	u := Update{Head: "h1", FullRebuild: true, Upserts: []ItemDoc{
		BuildDoc("dittocad", "PERF-01", "items/dittocad/PERF-01.md", []byte("---\nid: PERF-01\nkind: task\ntitle: cad\nstate: ready\n---\n"), "b1", "h1"),
		BuildDoc("moonshine", "PERF-01", "items/moonshine/PERF-01.md", []byte("---\nid: PERF-01\nkind: task\ntitle: ms\nstate: ready\n---\n"), "b2", "h1"),
	}}
	m := NewMemStore()
	if err := m.Apply(context.Background(), u); err != nil {
		t.Fatal(err)
	}
	if len(m.Items) != 2 || m.Items["moonshine~PERF-01"].BlobSHA != "b2" {
		t.Fatalf("mem: %v", m.Items)
	}
	if os.Getenv("FIRESTORE_EMULATOR_HOST") == "" {
		return
	}
	ctx := context.Background()
	c, err := firestore.NewClientWithDatabase(ctx, "demo-dockey", "dittospace")
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if err := (&FirestoreStore{Client: c}).Apply(ctx, u); err != nil {
		t.Fatal(err)
	}
	for _, k := range []string{"dittocad~PERF-01", "moonshine~PERF-01"} {
		if _, err := c.Collection("items").Doc(k).Get(ctx); err != nil {
			t.Fatalf("%s: %v", k, err)
		}
	}
}
