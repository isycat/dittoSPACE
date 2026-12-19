package backlog

import (
	"context"
	"sort"
	"sync"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

// Claims (spec §5, "No double work"): a coordinator holds an item's claim, a
// lease of up to MaxClaimMinutes, before it moves the item to in_progress. A
// second coordinator gets claim_conflict {held_by, until}. Several coordinators
// may be assigned; only the claim holder moves the state. Leases expire, so a
// stalled coordinator frees the item. Members are never blocked by claims.

const (
	CodeClaimConflict   = "claim_conflict"
	MaxClaimMinutes     = 120
	DefaultClaimMinutes = 60
)

// Claim is a lease on one item.
type Claim struct {
	By    string    `json:"held_by" yaml:"by"`
	Until time.Time `json:"until" yaml:"until"`
}

// ClaimStore keeps claims by item key (project/id). Service.Claims nil: an
// in-memory store.
type ClaimStore interface {
	GetClaim(key string) (Claim, bool)
	SetClaim(key string, c *Claim) // nil removes
}

// ClaimReleaser is an optional extension of ClaimStore that drops every claim
// held by one coordinator (used when a coordinator deregisters).
type ClaimReleaser interface {
	ReleaseClaimsBy(by string) []string
}

type memClaims struct {
	mu sync.Mutex
	m  map[string]Claim
}

func (m *memClaims) GetClaim(k string) (Claim, bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	c, ok := m.m[k]
	return c, ok
}

func (m *memClaims) SetClaim(k string, c *Claim) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.m == nil {
		m.m = map[string]Claim{}
	}
	if c == nil {
		delete(m.m, k)
		return
	}
	m.m[k] = *c
}

func (m *memClaims) ReleaseClaimsBy(by string) []string {
	m.mu.Lock()
	defer m.mu.Unlock()
	var keys []string
	for k, c := range m.m {
		if c.By == by {
			keys = append(keys, k)
			delete(m.m, k)
		}
	}
	sort.Strings(keys)
	return keys
}

func (s *Service) claims() ClaimStore {
	s.claimOnce.Do(func() {
		if s.Claims == nil {
			s.Claims = &memClaims{}
		}
	})
	return s.Claims
}

func (s *Service) now() time.Time {
	if s.Now != nil {
		return s.Now()
	}
	return time.Now()
}

// ClaimOf returns the live claim on an item, if any.
func (s *Service) ClaimOf(e *Entry) (Claim, bool) {
	c, ok := s.claims().GetClaim(e.Key())
	if !ok || !c.Until.After(s.now()) {
		return Claim{}, false
	}
	return c, true
}

// ClaimConflictError carries who holds a claim.
type ClaimConflictError struct{ Claim Claim }

func (e *ClaimConflictError) Error() string {
	return "claimed by " + e.Claim.By + " until " + e.Claim.Until.UTC().Format(time.RFC3339)
}

// Acquire takes or renews the claim on ref for minutes (≤120, default 60).
func (s *Service) Acquire(ctx context.Context, by gitstore.Actor, ref string, minutes int) (*Entry, Claim, error) {
	e, err := s.Get(ctx, ref)
	if err != nil {
		return nil, Claim{}, err
	}
	if minutes <= 0 {
		minutes = DefaultClaimMinutes
	}
	if minutes > MaxClaimMinutes {
		return nil, Claim{}, errf(CodeInvalid, "a claim lasts at most %d minutes; renew it while working", MaxClaimMinutes)
	}
	s.claimMu.Lock()
	defer s.claimMu.Unlock()
	if c, ok := s.ClaimOf(e); ok && c.By != by.ID {
		return e, c, &ClaimConflictError{c}
	}
	c := Claim{By: by.ID, Until: s.now().Add(time.Duration(minutes) * time.Minute)}
	s.claims().SetClaim(e.Key(), &c)
	return e, c, nil
}

// Release drops by's claim on ref (no error if it held none).
func (s *Service) Release(ctx context.Context, by gitstore.Actor, ref string) (*Entry, error) {
	e, err := s.Get(ctx, ref)
	if err != nil {
		return nil, err
	}
	s.claimMu.Lock()
	defer s.claimMu.Unlock()
	if c, ok := s.claims().GetClaim(e.Key()); ok && (c.By == by.ID || !c.Until.After(s.now())) {
		s.claims().SetClaim(e.Key(), nil)
	}
	return e, nil
}

// ReleaseAll drops every claim held by coordinator id and returns their keys.
func (s *Service) ReleaseAll(by string) []string {
	s.claimMu.Lock()
	defer s.claimMu.Unlock()
	if rel, ok := s.claims().(ClaimReleaser); ok {
		return rel.ReleaseClaimsBy(by)
	}
	return nil
}

// checkClaim runs before a coordinator changes an item's state: moving to
// in_progress takes the claim (or fails with claim_conflict); any other state
// change by a coordinator that doesn't hold a live claim fails too. Moving out
// of in_progress releases the holder's claim.
func (s *Service) checkClaim(by gitstore.Actor, e *Entry, state string) error {
	if !by.Agent {
		if state != "in_progress" {
			s.claims().SetClaim(e.Key(), nil)
		}
		return nil
	}
	s.claimMu.Lock()
	defer s.claimMu.Unlock()
	c, held := s.ClaimOf(e)
	if held && c.By != by.ID {
		return &ClaimConflictError{c}
	}
	if state == "in_progress" {
		until := s.now().Add(DefaultClaimMinutes * time.Minute)
		if held && c.Until.After(until) {
			until = c.Until
		}
		s.claims().SetClaim(e.Key(), &Claim{By: by.ID, Until: until})
		return nil
	}
	if held {
		s.claims().SetClaim(e.Key(), nil)
	}
	return nil
}
