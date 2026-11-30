package main

import (
	"os"
	"strings"
	"testing"
	"time"

	"kratis-connector/rpc"
)

func TestParseConfig_AllFlags(t *testing.T) {
	cfg, err := ParseConfig([]string{
		"--mode", "daemon",
		"--token", "test-token",
		"--server-url", "ws://localhost:8080",
	})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.Mode != "daemon" {
		t.Errorf("expected mode 'daemon', got '%s'", cfg.Mode)
	}
	if cfg.Token != "test-token" {
		t.Errorf("expected token 'test-token', got '%s'", cfg.Token)
	}
	if cfg.ServerURL != "ws://localhost:8080" {
		t.Errorf("expected server URL 'ws://localhost:8080', got '%s'", cfg.ServerURL)
	}
	if cfg.Workspace == "" {
		t.Error("expected non-empty workspace")
	}
}

func TestParseConfig_EnvFallback(t *testing.T) {
	// Set env vars
	if err := os.Setenv("KRATIS_TOKEN", "env-token"); err != nil {
		t.Fatalf("failed to set env: %v", err)
	}
	if err := os.Setenv("KRATIS_SERVER_URL", "ws://env-server:8080"); err != nil {
		t.Fatalf("failed to set env: %v", err)
	}
	defer func() {
		_ = os.Unsetenv("KRATIS_TOKEN")
		_ = os.Unsetenv("KRATIS_SERVER_URL")
	}()

	cfg, err := ParseConfig([]string{})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.Token != "env-token" {
		t.Errorf("expected token 'env-token', got '%s'", cfg.Token)
	}
	if cfg.ServerURL != "ws://env-server:8080" {
		t.Errorf("expected server URL 'ws://env-server:8080', got '%s'", cfg.ServerURL)
	}
}

func TestParseConfig_FlagOverridesEnv(t *testing.T) {
	if err := os.Setenv("KRATIS_TOKEN", "env-token"); err != nil {
		t.Fatalf("failed to set env: %v", err)
	}
	if err := os.Setenv("KRATIS_SERVER_URL", "ws://env-server:8080"); err != nil {
		t.Fatalf("failed to set env: %v", err)
	}
	defer func() {
		_ = os.Unsetenv("KRATIS_TOKEN")
		_ = os.Unsetenv("KRATIS_SERVER_URL")
	}()

	cfg, err := ParseConfig([]string{
		"--token", "flag-token",
		"--server-url", "ws://flag-server:8080",
	})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.Token != "flag-token" {
		t.Errorf("expected flag token 'flag-token', got '%s'", cfg.Token)
	}
	if cfg.ServerURL != "ws://flag-server:8080" {
		t.Errorf("expected flag server URL 'ws://flag-server:8080', got '%s'", cfg.ServerURL)
	}
}

func TestParseConfig_MissingToken(t *testing.T) {
	// Ensure env is clear
	_ = os.Unsetenv("KRATIS_TOKEN")
	_ = os.Unsetenv("KRATIS_SERVER_URL")

	_, err := ParseConfig([]string{
		"--server-url", "ws://localhost:8080",
	})
	if err == nil {
		t.Fatal("expected error for missing token")
	}
	if !strings.Contains(err.Error(), "token is required") {
		t.Errorf("unexpected error message: %v", err)
	}
}

func TestParseConfig_MissingServerURL(t *testing.T) {
	_ = os.Unsetenv("KRATIS_TOKEN")
	_ = os.Unsetenv("KRATIS_SERVER_URL")

	_, err := ParseConfig([]string{
		"--token", "test-token",
	})
	if err == nil {
		t.Fatal("expected error for missing server-url")
	}
	if !strings.Contains(err.Error(), "server-url is required") {
		t.Errorf("unexpected error message: %v", err)
	}
}

func TestParseConfig_DefaultMode(t *testing.T) {
	cfg, err := ParseConfig([]string{
		"--token", "test-token",
		"--server-url", "ws://localhost:8080",
	})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.Mode != "sidecar" {
		t.Errorf("expected default mode 'sidecar', got '%s'", cfg.Mode)
	}
}

func TestParseConfig_InvalidFlag(t *testing.T) {
	_, err := ParseConfig([]string{"--unknown-flag"})
	if err == nil {
		t.Fatal("expected error for unknown flag")
	}
}

func TestParseConfig_PromptQuietPeriodFlagAndEnv(t *testing.T) {
	t.Setenv("KRATIS_PROMPT_QUIET_PERIOD", "2s")
	cfg, err := ParseConfig([]string{"--token", "t", "--server-url", "ws://localhost:8080"})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.PromptQuietPeriod != 2*time.Second {
		t.Errorf("expected env PromptQuietPeriod 2s, got %v", cfg.PromptQuietPeriod)
	}

	cfg, err = ParseConfig([]string{
		"--token", "t",
		"--server-url", "ws://localhost:8080",
		"--prompt-quiet-period", "750ms",
	})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.PromptQuietPeriod != 750*time.Millisecond {
		t.Errorf("expected flag PromptQuietPeriod 750ms, got %v", cfg.PromptQuietPeriod)
	}

	if _, err := ParseConfig([]string{
		"--token", "t",
		"--server-url", "ws://localhost:8080",
		"--prompt-quiet-period", "-1s",
	}); err == nil {
		t.Fatal("expected error for negative --prompt-quiet-period")
	}
}

func TestParseConfig_DefaultPromptQuietPeriod(t *testing.T) {
	cfg, err := ParseConfig([]string{"--token", "t", "--server-url", "ws://localhost:8080"})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.PromptQuietPeriod != rpc.DefaultPromptQuietPeriod {
		t.Errorf("expected default %v, got %v", rpc.DefaultPromptQuietPeriod, cfg.PromptQuietPeriod)
	}
}

func TestShouldRunShareCLI(t *testing.T) {
	cases := []struct {
		name     string
		args     []string
		wantOK   bool
		wantArgs []string
	}{
		{
			name:     "symlink invocation",
			args:     []string{"/kratis/bin/kratis-share", "attachment", "--file", "a.png"},
			wantOK:   true,
			wantArgs: []string{"attachment", "--file", "a.png"},
		},
		{
			name:     "subcommand invocation",
			args:     []string{"/usr/local/bin/kratis-connector", "share", "preview", "--port", "3000"},
			wantOK:   true,
			wantArgs: []string{"preview", "--port", "3000"},
		},
		{
			name:   "daemon invocation",
			args:   []string{"/usr/local/bin/kratis-connector", "--mode=sidecar", "--token=t"},
			wantOK: false,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			gotArgs, gotOK := shouldRunShareCLI(tc.args)
			if gotOK != tc.wantOK {
				t.Fatalf("shouldRunShareCLI(%v) ok = %v, want %v", tc.args, gotOK, tc.wantOK)
			}
			if !gotOK {
				return
			}
			if len(gotArgs) != len(tc.wantArgs) {
				t.Fatalf("args = %v, want %v", gotArgs, tc.wantArgs)
			}
			for i := range gotArgs {
				if gotArgs[i] != tc.wantArgs[i] {
					t.Errorf("args[%d] = %q, want %q", i, gotArgs[i], tc.wantArgs[i])
				}
			}
		})
	}
}
