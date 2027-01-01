//go:build android

package core

import "github.com/AFK-in-RL/tsubasa/netcfg"

// notifyPlatformNetworkChanged wakes tsubasa's Android netcfg watcher.
func notifyPlatformNetworkChanged() {
	netcfg.Changed()
}
