package main

import (
	"os"
	"path/filepath"
	"testing"
)

func machineWith(t *testing.T, files map[string]string) string {
	t.Helper()
	root := t.TempDir()
	for name, content := range files {
		file := filepath.Join(root, name)
		if err := os.MkdirAll(filepath.Dir(file), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(file, []byte(content), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	return root
}

func TestUsageOfAContainerAndOfAWholeMachine(t *testing.T) {
	const memory = "MemTotal:  1000 kB\nMemFree: 1 kB\nMemAvailable:  600 kB\n"
	for name, test := range map[string]struct {
		files map[string]string
		want  consumption
	}{
		"new control groups": {map[string]string{
			"proc/meminfo":                 memory,
			"sys/fs/cgroup/cpu.stat":       "usage_usec 5000000\nuser_usec 1\n",
			"sys/fs/cgroup/memory.current": "300000\n",
			"sys/fs/cgroup/memory.stat":    "anon 1\ninactive_file 100000\n",
			"sys/fs/cgroup/memory.max":     "400000\n",
			"sys/fs/cgroup/memory.events":  "oom 3\noom_kill 2\n",
		}, consumption{CPUMillis: 5000, MemoryBytes: 200000, MemoryLimitBytes: 400000, OutOfMemory: 2}},
		"no limit": {map[string]string{
			"proc/meminfo": memory, "sys/fs/cgroup/memory.current": "300000\n", "sys/fs/cgroup/memory.max": "max\n",
		}, consumption{MemoryBytes: 300000, MemoryLimitBytes: 1024000}},
		"old control groups": {map[string]string{
			"proc/meminfo":                               memory,
			"sys/fs/cgroup/cpuacct/cpuacct.usage":        "7000000000\n",
			"sys/fs/cgroup/memory/memory.usage_in_bytes": "300000\n",
			"sys/fs/cgroup/memory/memory.stat":           "total_inactive_file 50000\n",
			"sys/fs/cgroup/memory/memory.limit_in_bytes": "9223372036854771712\n",
			"sys/fs/cgroup/memory/memory.oom_control":    "under_oom 0\noom_kill 1\n",
		}, consumption{CPUMillis: 7000, MemoryBytes: 250000, MemoryLimitBytes: 1024000, OutOfMemory: 1}},
		"a virtual machine": {map[string]string{
			"proc/meminfo": memory, "proc/vmstat": "oom_kill 4\n", "proc/stat": "cpu  100 10 50 9999 9999 20 20 0 0 0\ncpu0 1\n",
		}, consumption{CPUMillis: 2000, MemoryBytes: 409600, MemoryLimitBytes: 1024000, OutOfMemory: 4}},
	} {
		t.Run(name, func(t *testing.T) {
			got := measure(machineWith(t, test.files), t.TempDir())
			if got.DiskBytes <= 0 || got.DiskTotalBytes < got.DiskBytes {
				t.Errorf("the disk: %+v", got)
			}
			got.DiskBytes, got.DiskTotalBytes = 0, 0
			if got != test.want {
				t.Errorf("got %+v, want %+v", got, test.want)
			}
		})
	}
}
