package main

import (
	"encoding/binary"
	"fmt"
	"os"
	"syscall"
	"unsafe"
)

const (
	evSyn      = 0x00
	evKey      = 0x01
	evRel      = 0x02
	synReport  = 0x00
	relWheel   = 0x08
	relHWheel  = 0x06
	btnLeft    = 0x110
	btnRight   = 0x111
	btnMiddle  = 0x112
	uiSetEvBit = 0x40045564
	uiSetKey   = 0x40045565
	uiSetRel   = 0x40045566
	uiDevSetup = 0x405c5503
	uiDevCreat = 0x5501
	uiDevDestr = 0x5502
	busVirtual = 0x06
)

type inputID struct {
	Bustype uint16
	Vendor  uint16
	Product uint16
	Version uint16
}

type uinputSetup struct {
	ID           inputID
	Name         [80]byte
	FfEffectsMax uint32
}

type inputEvent struct {
	Sec   int64
	Usec  int64
	Type  uint16
	Code  uint16
	Value int32
}

type VirtualMouse struct {
	f *os.File
}

func OpenVirtualMouse() (*VirtualMouse, error) {
	f, err := os.OpenFile("/dev/uinput", os.O_WRONLY|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, fmt.Errorf("open /dev/uinput: %w", err)
	}
	fd := f.Fd()
	ioctl := func(req uintptr, val uintptr) error {
		_, _, errno := syscall.Syscall(syscall.SYS_IOCTL, fd, req, val)
		if errno != 0 {
			return errno
		}
		return nil
	}

	for _, ev := range []uintptr{evKey, evRel} {
		if err := ioctl(uiSetEvBit, ev); err != nil {
			f.Close()
			return nil, err
		}
	}
	for _, k := range []uintptr{btnLeft, btnRight, btnMiddle} {
		if err := ioctl(uiSetKey, k); err != nil {
			f.Close()
			return nil, err
		}
	}
	for _, r := range []uintptr{relWheel, relHWheel} {
		if err := ioctl(uiSetRel, r); err != nil {
			f.Close()
			return nil, err
		}
	}

	var setup uinputSetup
	setup.ID = inputID{Bustype: busVirtual, Vendor: 0x1209, Product: 0x4844, Version: 1}
	copy(setup.Name[:], "HyperDesk Sidecar Touch")
	_, _, errno := syscall.Syscall(syscall.SYS_IOCTL, fd, uiDevSetup, uintptr(unsafe.Pointer(&setup)))
	if errno != 0 {
		f.Close()
		return nil, fmt.Errorf("UI_DEV_SETUP: %v", errno)
	}
	if err := ioctl(uiDevCreat, 0); err != nil {
		f.Close()
		return nil, fmt.Errorf("UI_DEV_CREATE: %w", err)
	}
	return &VirtualMouse{f: f}, nil
}

func (m *VirtualMouse) emit(evType, code uint16, value int32) {
	if m == nil || m.f == nil {
		return
	}
	ev := inputEvent{Type: evType, Code: code, Value: value}
	var buf [24]byte
	binary.LittleEndian.PutUint64(buf[0:8], uint64(ev.Sec))
	binary.LittleEndian.PutUint64(buf[8:16], uint64(ev.Usec))
	binary.LittleEndian.PutUint16(buf[16:18], ev.Type)
	binary.LittleEndian.PutUint16(buf[18:20], ev.Code)
	binary.LittleEndian.PutUint32(buf[20:24], uint32(ev.Value))
	_, _ = m.f.Write(buf[:])
}

func (m *VirtualMouse) sync() {
	m.emit(evSyn, synReport, 0)
}

func (m *VirtualMouse) LeftDown()  { m.emit(evKey, btnLeft, 1); m.sync() }
func (m *VirtualMouse) LeftUp()    { m.emit(evKey, btnLeft, 0); m.sync() }
func (m *VirtualMouse) RightClick() {
	m.emit(evKey, btnRight, 1)
	m.sync()
	m.emit(evKey, btnRight, 0)
	m.sync()
}
func (m *VirtualMouse) Scroll(steps int32) {
	if steps == 0 {
		return
	}
	m.emit(evRel, relWheel, steps)
	m.sync()
}

func (m *VirtualMouse) Close() {
	if m == nil || m.f == nil {
		return
	}
	_, _, _ = syscall.Syscall(syscall.SYS_IOCTL, m.f.Fd(), uiDevDestr, 0)
	_ = m.f.Close()
	m.f = nil
}
