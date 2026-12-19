package main

import (
	"context"
	"flag"
	"fmt"
	"log"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"kratis-connector/rpc"
)

// AgentConfig holds the parsed configuration for the agent.
type AgentConfig struct {
	Mode              string
	Token             string
	ServerURL         string
	Workspace         string
	LogFile           string
	Debug             bool
	PromptQuietPeriod time.Duration
}

// ParseConfig parses command-line flags and environment variables into an AgentConfig.
// It returns an error if required configuration is missing.
func ParseConfig(args []string) (*AgentConfig, error) {
	fs := flag.NewFlagSet("kratis-connector", flag.ContinueOnError)
	modeFlag := fs.String("mode", "sidecar", "Agent mode (daemon or sidecar)")
	tokenFlag := fs.String("token", "", "Authentication token")
	serverURLFlag := fs.String("server-url", "", "Control plane WebSocket URL")
	logFileFlag := fs.String("log-file", "", "Path to log file (if set, all log output is written to this file)")
	debugFlag := fs.Bool("debug", false, "Relay sidecar-internal diagnostics into env.output")
	quietPeriodFlag := fs.String(
		"prompt-quiet-period", "", "Quiet settle duration after end_turn (e.g. 1s, 10s)")

	if err := fs.Parse(args); err != nil {
		return nil, err
	}

	quietPeriod := rpc.DefaultPromptQuietPeriod
	rawQuiet := strings.TrimSpace(*quietPeriodFlag)
	if rawQuiet == "" {
		rawQuiet = strings.TrimSpace(os.Getenv("KRATIS_PROMPT_QUIET_PERIOD"))
	}
	if rawQuiet != "" {
		parsed, err := time.ParseDuration(rawQuiet)
		if err != nil || parsed < 0 {
			return nil, fmt.Errorf("invalid prompt-quiet-period %q", rawQuiet)
		}
		quietPeriod = parsed
	}

	cfg := &AgentConfig{
		Mode:              *modeFlag,
		Token:             *tokenFlag,
		ServerURL:         *serverURLFlag,
		LogFile:           *logFileFlag,
		Debug:             *debugFlag,
		PromptQuietPeriod: quietPeriod,
	}

	if cfg.Token == "" {
		cfg.Token = os.Getenv("KRATIS_TOKEN")
	}
	if cfg.ServerURL == "" {
		cfg.ServerURL = os.Getenv("KRATIS_SERVER_URL")
	}

	workspace, err := os.Getwd()
	if err != nil {
		workspace = "."
	}
	cfg.Workspace = workspace

	if cfg.Token == "" {
		return nil, fmt.Errorf("token is required (provide via --token flag or KRATIS_TOKEN env var)")
	}
	if cfg.ServerURL == "" {
		return nil, fmt.Errorf("server-url is required (provide via --server-url flag or KRATIS_SERVER_URL env var)")
	}

	return cfg, nil
}

// shouldRunShareCLI reports whether os.Args invokes the kratis-share CLI alias or subcommand,
// returning the CLI argument slice when true.
func shouldRunShareCLI(args []string) ([]string, bool) {
	if len(args) > 0 && filepath.Base(args[0]) == "kratis-share" {
		return args[1:], true
	}
	if len(args) > 1 && args[1] == "share" {
		return args[2:], true
	}
	return nil, false
}

// shouldRunPrCLI reports whether os.Args invokes the kratis-pr CLI alias or subcommand,
// returning the CLI argument slice when true.
func shouldRunPrCLI(args []string) ([]string, bool) {
	if len(args) > 0 && filepath.Base(args[0]) == "kratis-pr" {
		return args[1:], true
	}
	if len(args) > 1 && args[1] == "pr" {
		return args[2:], true
	}
	return nil, false
}

// shouldRunSkillCLI reports whether os.Args invokes the kratis-skill CLI alias or subcommand,
// returning the CLI argument slice when true.
func shouldRunSkillCLI(args []string) ([]string, bool) {
	if len(args) > 0 && filepath.Base(args[0]) == "kratis-skill" {
		return args[1:], true
	}
	if len(args) > 1 && args[1] == "skill" {
		return args[2:], true
	}
	return nil, false
}

func main() {
	// Background git reads (diff-check status hashes, publish preview) must never
	// opportunistically write .git/index.lock, or they collide with the publish
	// flow's required locks (git add / git write-tree). GIT_OPTIONAL_LOCKS=0 only
	// disables opportunistic refresh writes; required locks still work intact.
	if err := os.Setenv("GIT_OPTIONAL_LOCKS", "0"); err != nil {
		log.Fatalf("Error: failed to set GIT_OPTIONAL_LOCKS: %v", err)
	}

	if shareArgs, ok := shouldRunShareCLI(os.Args); ok {
		os.Exit(rpc.RunShareCLI(shareArgs, os.Stdout, os.Stderr))
	}
	if prArgs, ok := shouldRunPrCLI(os.Args); ok {
		os.Exit(rpc.RunPrCLI(prArgs, os.Stdout, os.Stderr))
	}
	if skillArgs, ok := shouldRunSkillCLI(os.Args); ok {
		os.Exit(rpc.RunSkillCLI(skillArgs, os.Stdout, os.Stderr))
	}

	cfg, err := ParseConfig(os.Args[1:])
	if err != nil {
		log.Fatalf("Error: %v", err)
	}

	// If --log-file is specified, redirect all log output to the file.
	// This is essential when running in detached mode (docker exec -d) where
	// stdout/stderr is not captured by Docker's logging driver.
	if cfg.LogFile != "" {
		f, err := os.OpenFile(cfg.LogFile, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0600)
		if err != nil {
			// Can't use log.Printf here since we're trying to set up logging
			fmt.Fprintf(os.Stderr, "Warning: failed to open log file %s: %v\n", cfg.LogFile, err)
		} else {
			log.SetOutput(f)
			defer func() {
				if err := f.Close(); err != nil {
					log.Printf("Failed to close log file: %v", err)
				}
			}()
		}
	}

	log.Printf("Starting Kratis Connector (kratis-connector) version %s in mode: %s", rpc.ConnectorVersion(), cfg.Mode)
	log.Printf("Server URL: %s", cfg.ServerURL) //nolint:gosec // G706: config value, not attacker-controlled
	log.Printf("Workspace directory: %s", cfg.Workspace)

	client := rpc.NewClient(cfg.ServerURL, cfg.Token, cfg.Workspace)
	client.SetDebug(cfg.Debug)
	client.SetPromptQuietPeriod(cfg.PromptQuietPeriod)

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	client.Start(ctx)
	log.Println("Kratis Connector stopped.")
}
