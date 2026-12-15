package winsys

import "errors"

// ErrRunning means another companion instance already runs for this user.
var ErrRunning = errors.New("winsys: companion already running")
