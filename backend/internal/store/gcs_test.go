package store

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"gopkg.in/yaml.v3"
)

type pacedMemPersister struct {
	mu       sync.Mutex
	minInt   time.Duration
	saveWait time.Duration
	saves    int
	last     []byte
}

func (p *pacedMemPersister) MinSaveInterval() time.Duration { return p.minInt }
func (p *pacedMemPersister) Load() ([]byte, error)          { return nil, nil }
func (p *pacedMemPersister) Save(b []byte) error {
	if p.saveWait > 0 {
		time.Sleep(p.saveWait)
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	p.saves++
	p.last = append([]byte(nil), b...)
	return nil
}

// Concurrent Updates during a burst (such as @all-coordinators waking 10
// coordinators at once) coalesce into a tiny number of paced writes while
// preserving every mutation durably before Update returns.
func TestStoreCoalescesPacedSaves(t *testing.T) {
	per := &pacedMemPersister{minInt: 50 * time.Millisecond, saveWait: 20 * time.Millisecond}
	st, err := Open(per)
	if err != nil {
		t.Fatal(err)
	}
	const n = 12
	var wg sync.WaitGroup
	errs := make(chan error, n)
	for i := 0; i < n; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			errs <- st.Update(func(s *State) error {
				s.Agent(fmt.Sprintf("coord-%d", i)).Note = fmt.Sprintf("ack-%d", i)
				return nil
			})
		}(i)
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		if err != nil {
			t.Fatalf("update failed: %v", err)
		}
	}
	per.mu.Lock()
	saves, raw := per.saves, per.last
	per.mu.Unlock()
	if saves >= n/2 {
		t.Fatalf("expected burst coalescing, got %d saves for %d concurrent updates", saves, n)
	}
	var got State
	if err := yaml.Unmarshal(raw, &got); err != nil {
		t.Fatalf("unmarshal snapshot: %v", err)
	}
	for i := 0; i < n; i++ {
		id := fmt.Sprintf("coord-%d", i)
		if a := got.Agents[id]; a == nil || a.Note != fmt.Sprintf("ack-%d", i) {
			t.Fatalf("missing persisted update for %s: %+v", id, a)
		}
	}
}

func TestGCSSaveRetries429(t *testing.T) {
	var calls atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if calls.Add(1) <= 2 {
			w.WriteHeader(http.StatusTooManyRequests)
			_, _ = w.Write([]byte(`{"error":{"code":429}}`))
			return
		}
		w.WriteHeader(http.StatusOK)
	}))
	defer srv.Close()

	g := &GCSPersister{
		Bucket:      "b",
		Object:      "proof/state.yaml",
		HTTP:        srv.Client(),
		UploadBase:  srv.URL,
		MinInterval: time.Millisecond,
		Sleep:       func(time.Duration) {},
		TokenFn:     func() (string, error) { return "tok", nil },
	}
	if err := g.Save([]byte("ok: true\n")); err != nil {
		t.Fatalf("Save failed after 429 retries: %v", err)
	}
	if calls.Load() != 3 {
		t.Fatalf("calls = %d, want 3", calls.Load())
	}
}
