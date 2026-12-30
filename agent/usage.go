package main

import (
	"encoding/json"
	"math"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
)

// consumption is how much of its machine the container uses now. What can't be known is 0.
type consumption struct {
	// CPUMillis is all the CPU time since the start.
	CPUMillis   int64 `json:"cpu_millis"`
	MemoryBytes int64 `json:"memory_bytes"`
	// MemoryLimitBytes is where the kernel begins to end programs.
	MemoryLimitBytes int64 `json:"memory_limit_bytes"`
	// OutOfMemory is how many programs the kernel has ended for that.
	OutOfMemory int64 `json:"out_of_memory"`
	// Of the disk that has the project folder. On a person's computer it is that of the computer.
	DiskBytes      int64 `json:"disk_bytes"`
	DiskTotalBytes int64 `json:"disk_total_bytes"`
}

func usageHandler(workspace string) http.HandlerFunc {
	return func(w http.ResponseWriter, _ *http.Request) {
		_ = json.NewEncoder(w).Encode(measure("/", workspace))
	}
}

// measure asks the container's control group, in its new or old form. A virtual machine has none, and is
// measured as a whole.
func measure(root, workspace string) consumption {
	groups := filepath.Join(root, "sys/fs/cgroup")
	machine := table(filepath.Join(root, "proc/meminfo"))
	total := machine["MemTotal"] * 1024
	var now consumption
	if used := number(filepath.Join(groups, "memory.current")); used > 0 {
		now.CPUMillis = table(filepath.Join(groups, "cpu.stat"))["usage_usec"] / 1000
		now.MemoryBytes = used - table(filepath.Join(groups, "memory.stat"))["inactive_file"]
		now.MemoryLimitBytes = number(filepath.Join(groups, "memory.max"))
		now.OutOfMemory = table(filepath.Join(groups, "memory.events"))["oom_kill"]
	} else if used := number(filepath.Join(groups, "memory/memory.usage_in_bytes")); used > 0 {
		now.CPUMillis = number(filepath.Join(groups, "cpuacct/cpuacct.usage")) / 1_000_000
		now.MemoryBytes = used - table(filepath.Join(groups, "memory/memory.stat"))["total_inactive_file"]
		now.MemoryLimitBytes = number(filepath.Join(groups, "memory/memory.limit_in_bytes"))
		now.OutOfMemory = table(filepath.Join(groups, "memory/memory.oom_control"))["oom_kill"]
	} else {
		now.CPUMillis = busy(filepath.Join(root, "proc/stat"))
		now.MemoryBytes = total - machine["MemAvailable"]*1024
		now.OutOfMemory = table(filepath.Join(root, "proc/vmstat"))["oom_kill"]
	}
	// Without a limit there is a word, or a number larger than any memory.
	if now.MemoryLimitBytes <= 0 || now.MemoryLimitBytes > total && total > 0 {
		now.MemoryLimitBytes = total
	}
	var disk syscall.Statfs_t
	if syscall.Statfs(workspace, &disk) == nil {
		size := int64(disk.Bsize)
		now.DiskBytes = int64(disk.Blocks-disk.Bfree) * size
		// Without what only root may use, as df counts it.
		now.DiskTotalBytes = now.DiskBytes + int64(disk.Bavail)*size
	}
	return now
}

func number(file string) int64 {
	content, err := os.ReadFile(file)
	if err != nil {
		return 0
	}
	value, err := strconv.ParseInt(strings.TrimSpace(string(content)), 10, 64)
	if err != nil {
		return 0
	}
	return value
}

// table reads lines of a name and a number, with or without a colon after the name.
func table(file string) map[string]int64 {
	content, _ := os.ReadFile(file)
	values := map[string]int64{}
	for _, line := range strings.Split(string(content), "\n") {
		fields := strings.Fields(line)
		if len(fields) < 2 {
			continue
		}
		if value, err := strconv.ParseInt(fields[1], 10, 64); err == nil {
			values[strings.TrimSuffix(fields[0], ":")] = value
		}
	}
	return values
}

// busy is the CPU time of the whole machine that was not spent waiting.
func busy(file string) int64 {
	content, _ := os.ReadFile(file)
	line, _, _ := strings.Cut(string(content), "\n")
	var ticks int64
	// user, nice, system, then idle and waiting for a disk, then two kinds of interrupts.
	for i, field := range strings.Fields(line) {
		if i >= 1 && i <= 7 && i != 4 && i != 5 {
			value, _ := strconv.ParseInt(field, 10, 64)
			ticks += min(value, math.MaxInt64/100)
		}
	}
	return ticks * 10 // there are 100 in a second
}
