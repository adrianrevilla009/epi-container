package main

import (
	"encoding/binary"
	"io"
	"os"
	"os/signal"
	"sync"
	"syscall"

	"golang.org/x/term"
)

// attachTerminal is attach for a person at a terminal, such as over SSH: it takes what is typed
// as it is, and tells the agent about the size of the window.
func attachTerminal(address, name string, keyboard *os.File, screen io.Writer) error {
	descriptor := int(keyboard.Fd())
	if !term.IsTerminal(descriptor) {
		return attach(address, name, keyboard, screen)
	}
	old, err := term.MakeRaw(descriptor)
	if err != nil {
		return err
	}
	defer func() { _ = term.Restore(descriptor, old) }()

	reader, writer := io.Pipe()
	var mu sync.Mutex
	send := func(kind byte, payload []byte) error {
		mu.Lock()
		defer mu.Unlock()
		_, err := writer.Write(append(binary.BigEndian.AppendUint16([]byte{kind}, uint16(len(payload))), payload...))
		return err
	}
	resized := make(chan os.Signal, 1)
	signal.Notify(resized, syscall.SIGWINCH)
	resized <- syscall.SIGWINCH // and once at the start
	go func() {
		for range resized {
			if cols, rows, err := term.GetSize(descriptor); err == nil {
				size := binary.BigEndian.AppendUint16(nil, uint16(cols))
				_ = send(frameResize, binary.BigEndian.AppendUint16(size, uint16(rows)))
			}
		}
	}()
	go func() {
		buffer := make([]byte, 4096)
		for {
			n, err := keyboard.Read(buffer)
			if n > 0 && send(frameData, buffer[:n]) != nil {
				return
			}
			if err != nil {
				_ = writer.Close()
				return
			}
		}
	}()
	return attach(address, name, reader, screen)
}
