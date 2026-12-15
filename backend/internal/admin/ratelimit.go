package admin

import (
	"net/http"
	"sync"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/authz"
)

// Limiter is a per-IP fixed-window limiter, in memory (spec §10: per-IP
// limiter on unauthenticated endpoints). One instance only, so no sharing.
type Limiter struct {
	PerMinute int
	mu        sync.Mutex
	win       time.Time
	counts    map[string]int
}

func (l *Limiter) Wrap(h http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !l.allow(authz.ClientIP(r), time.Now()) {
			w.Header().Set("Retry-After", "60")
			http.Error(w, "rate limited", http.StatusTooManyRequests)
			return
		}
		h.ServeHTTP(w, r)
	})
}

func (l *Limiter) allow(ip string, now time.Time) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	if now.Sub(l.win) >= time.Minute || l.counts == nil {
		l.win, l.counts = now, map[string]int{}
	}
	l.counts[ip]++
	return l.counts[ip] <= l.PerMinute
}
