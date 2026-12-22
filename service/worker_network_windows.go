//go:build windows

package main

// Flush any routes/DNS left on Yumi's Wintun adapter if the worker crashed or had to be killed
// before its own deferred cleanAdapter() ran. Safe and idempotent when the adapter is already gone.
func restoreWorkerNetwork() {
	cleanAdapter()
}
