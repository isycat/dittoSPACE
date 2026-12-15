//go:build !windows

package credstore

// Development builds only: no encryption outside Windows.
func protect(plain []byte) ([]byte, error) { return append([]byte(nil), plain...), nil }
func unprotect(enc []byte) ([]byte, error) { return append([]byte(nil), enc...), nil }
