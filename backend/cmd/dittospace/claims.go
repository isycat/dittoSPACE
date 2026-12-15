package main

import (
	"github.com/isycat/dittoSPACE/backend/internal/backlog"
	"github.com/isycat/dittoSPACE/backend/internal/store"
)

// storeClaims keeps backlog claims in the state snapshot so leases survive a
// cold start.
type storeClaims struct{ st *store.Store }

func (s storeClaims) GetClaim(k string) (backlog.Claim, bool) {
	var c backlog.Claim
	ok := false
	s.st.View(func(st *store.State) {
		if v := st.Claims[k]; v != nil {
			c, ok = backlog.Claim{By: v.By, Until: v.Until}, true
		}
	})
	return c, ok
}

func (s storeClaims) SetClaim(k string, c *backlog.Claim) {
	_ = s.st.Update(func(st *store.State) error {
		if c == nil {
			delete(st.Claims, k)
		} else {
			st.Claims[k] = &store.ItemClaim{By: c.By, Until: c.Until}
		}
		return nil
	})
}
