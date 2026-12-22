package tun

import (
	"context"
	"net"
	"sync"
	"sync/atomic"

	"github.com/xtls/xray-core/common/errors"
)

// InterfaceUpdater caches the active physical outbound interface lock-free for socket
// dial controllers and preserves the last known good interface across transient OS
// interface-enumeration errors or misses.
type InterfaceUpdater struct {
	updateMu  sync.Mutex
	tunIndex  int
	fixedName string
	finder    func(tunIndex int, fixedName string) (*net.Interface, error)
	iface     atomic.Pointer[net.Interface]
}

func newInterfaceUpdater(tunIndex int, fixedName string) *InterfaceUpdater {
	return &InterfaceUpdater{
		tunIndex:  tunIndex,
		fixedName: fixedName,
		finder:    findOutboundInterface,
	}
}

func (u *InterfaceUpdater) Get() *net.Interface {
	if u == nil {
		return nil
	}
	return u.iface.Load()
}

func (u *InterfaceUpdater) Update() {
	if u == nil {
		return
	}
	u.updateMu.Lock()
	defer u.updateMu.Unlock()

	finder := u.finder
	if finder == nil {
		finder = findOutboundInterface
	}
	got, err := finder(u.tunIndex, u.fixedName)
	if err != nil {
		// Never overwrite a valid cached interface with nil on transient OS lookup
		// errors; dropping IP_UNICAST_IF would loop outbound traffic back into TUN.
		errors.LogInfoInner(context.Background(), err, "[tun] failed to update interface")
		return
	}
	if got == nil {
		errors.LogInfo(context.Background(), "[tun] failed to update interface > got == nil")
		return
	}

	cur := u.iface.Load()
	if cur != nil && cur.Index == got.Index && cur.Name == got.Name {
		return
	}

	copied := *got
	u.iface.Store(&copied)
	errors.LogInfo(context.Background(), "[tun] update interface ", copied.Name, " ", copied.Index)
}
