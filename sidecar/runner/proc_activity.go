package runner

import (
	"fmt"
	"os"
	"strconv"
	"strings"
)

type processActivitySample struct {
	cpuTicks   uint64
	ioBytes    uint64
	rootExited bool
}

func (s processActivitySample) advancedFrom(prev processActivitySample) bool {
	return s.cpuTicks > prev.cpuTicks || s.ioBytes > prev.ioBytes
}

// sampleProcessGroupActivity sums CPU ticks and I/O byte counters across all
// live Linux processes in the given process group so active session loads do not
// look idle while parsing large transcripts before writing to stdout. It also
// detects when the root agent process (pid == pgid) has exited or become a
// zombie even if a descendant keeps stdout open.
func sampleProcessGroupActivity(pgid int) (processActivitySample, bool) {
	if pgid <= 0 {
		return processActivitySample{}, false
	}
	entries, err := os.ReadDir("/proc")
	if err != nil {
		return processActivitySample{}, false
	}

	var sample processActivitySample
	found := false
	sawRoot := false

	for _, entry := range entries {
		if !entry.IsDir() {
			continue
		}
		pid, err := strconv.Atoi(entry.Name())
		if err != nil || pid <= 0 {
			continue
		}
		statPath := fmt.Sprintf("/proc/%d/stat", pid)
		statBytes, err := os.ReadFile(statPath) //nolint:gosec // G304: integer pid under /proc
		if err != nil {
			continue
		}
		state, pgrp, cpuTicks, ok := parseProcStat(string(statBytes))
		if !ok {
			continue
		}
		if pid == pgid {
			sawRoot = true
			if state == 'Z' || state == 'X' {
				sample.rootExited = true
			}
		}
		if pgrp != pgid {
			continue
		}
		found = true
		sample.cpuTicks += cpuTicks

		ioPath := fmt.Sprintf("/proc/%d/io", pid)
		if ioBytes, err := os.ReadFile(ioPath); err == nil { //nolint:gosec // G304: integer pid under /proc
			sample.ioBytes += parseProcIO(string(ioBytes))
		}
	}

	if !sawRoot {
		sample.rootExited = true
	}

	return sample, found || sample.rootExited
}

// parseProcStat extracts (state, pgrp, utime+stime+cutime+cstime) from /proc/<pid>/stat.
func parseProcStat(raw string) (byte, int, uint64, bool) {
	rp := strings.LastIndexByte(raw, ')')
	if rp < 0 || rp+1 >= len(raw) {
		return 0, 0, 0, false
	}
	// Fields after "(comm)": [0]=state [1]=ppid [2]=pgrp ... [11]=utime [12]=stime [13]=cutime [14]=cstime
	fields := strings.Fields(raw[rp+1:])
	if len(fields) <= 14 || len(fields[0]) == 0 {
		return 0, 0, 0, false
	}
	state := fields[0][0]
	pgrp, err := strconv.Atoi(fields[2])
	if err != nil {
		return 0, 0, 0, false
	}
	var ticks uint64
	for _, idx := range []int{11, 12, 13, 14} {
		v, err := strconv.ParseUint(fields[idx], 10, 64)
		if err != nil {
			return 0, 0, 0, false
		}
		ticks += v
	}
	return state, pgrp, ticks, true
}

// parseProcIO extracts rchar+wchar from /proc/<pid>/io.
func parseProcIO(raw string) uint64 {
	var total uint64
	for _, line := range strings.Split(raw, "\n") {
		if v, ok := strings.CutPrefix(line, "rchar:"); ok {
			if n, err := strconv.ParseUint(strings.TrimSpace(v), 10, 64); err == nil {
				total += n
			}
		} else if v, ok := strings.CutPrefix(line, "wchar:"); ok {
			if n, err := strconv.ParseUint(strings.TrimSpace(v), 10, 64); err == nil {
				total += n
			}
		}
	}
	return total
}
