package main

import (
	"errors"
	"fmt"
	"os"
	"runtime"
	"syscall"
)

const (
	prCapbsetDrop   = 24
	prSetNoNewPrivs = 38
)

// dropPrivileges starts this program again as an ordinary user that can never
// get any privilege back, for places that start containers as root. Docker does
// the same by itself. With keep, the user can get privileges back with sudo,
// for a machine that its owner gave root to.
func dropPrivileges(user int, keep bool, args []string) error {
	runtime.LockOSThread() // privileges belong to a thread; exec keeps those of this one
	for capability := uintptr(0); !keep; capability++ {
		_, _, err := syscall.RawSyscall(syscall.SYS_PRCTL, prCapbsetDrop, capability, 0)
		if errors.Is(err, syscall.EINVAL) {
			break // the kernel knows no more
		}
		if err != 0 {
			return fmt.Errorf("drop capability %d: %w", capability, err)
		}
	}
	if !keep {
		if _, _, err := syscall.RawSyscall6(syscall.SYS_PRCTL, prSetNoNewPrivs, 1, 0, 0, 0, 0); err != 0 {
			return fmt.Errorf("give up new privileges: %w", err)
		}
	}
	if err := errors.Join(syscall.Setgroups(nil), syscall.Setgid(user), syscall.Setuid(user)); err != nil {
		return err
	}
	program, err := os.Executable()
	if err != nil {
		return err
	}
	return syscall.Exec(program, append([]string{program, "serve"}, args...), os.Environ())
}
