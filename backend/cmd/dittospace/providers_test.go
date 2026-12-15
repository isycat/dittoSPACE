package main

import (
	"slices"
	"testing"
)

func TestAuthProviders(t *testing.T) {
	for in, want := range map[string][]string{
		"":                        {"google"},
		"google,github":           {"google", "github"},
		" GitHub , google;github": {"github", "google"},
		"twitter":                 {"google"},
	} {
		if got := authProviders(in); !slices.Equal(got, want) {
			t.Errorf("authProviders(%q) = %v, want %v", in, got, want)
		}
	}
}
