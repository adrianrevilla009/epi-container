// Command epi-agent runs inside every Epi container.
//
// "serve" is the container's main process: an HTTP server that runs commands
// and moves files. "call" is a tiny client for it, so that a runner that has
// no network path to the container (local Docker) can reach the same API
// through "docker exec". Runners that do have a path use HTTP directly.
//
// Nothing the agent reports is trusted by the backend: project code runs as
// the same user and could interfere with it.
package main

import (
	"errors"
	"flag"
	"fmt"
	"log"
	"net/http"
	"net/url"
	"os"
	"time"
)

func main() {
	if len(os.Args) < 2 {
		usage()
	}
	switch os.Args[1] {
	case "serve":
		serve(os.Args[2:])
	case "call":
		os.Exit(call(os.Args[2:], os.Stdin, os.Stdout, os.Stderr))
	case "ssh": // on stdin and stdout
		if err := serveSSH("/workspace", os.Stdin, os.Stdout); err != nil {
			log.Fatal(err)
		}
	case "preview": // of a port, on stdin and stdout
		if len(os.Args) != 3 {
			usage()
		}
		port, err := previewPort(os.Args[2])
		if err != nil {
			log.Fatal(err)
		}
		servePreview(port, os.Stdin, os.Stdout)
	case "attach": // to a terminal, on stdin and stdout
		flags := flag.NewFlagSet("attach", flag.ExitOnError)
		tty := flags.Bool("tty", false, "for a person, and not for a program that sends frames")
		_ = flags.Parse(os.Args[2:])
		if flags.NArg() != 1 {
			usage()
		}
		var err error
		if *tty {
			err = attachTerminal("127.0.0.1:7070", flags.Arg(0), os.Stdin, os.Stdout)
		} else {
			err = attach("127.0.0.1:7070", flags.Arg(0), os.Stdin, os.Stdout)
		}
		if err != nil {
			log.Fatal(err)
		}
	default:
		usage()
	}
}

func usage() {
	fmt.Fprintln(os.Stderr, "usage: epi-agent serve|call|ssh|attach|preview")
	os.Exit(2)
}

func serve(args []string) {
	flags := flag.NewFlagSet("serve", flag.ExitOnError)
	listen := flags.String("listen", "127.0.0.1:7070", "address to listen on")
	workspace := flags.String("workspace", "/workspace", "project directory")
	maxLife := flags.Duration("max-lifetime", 0, "exit after this long, which stops the container")
	user := flags.Int("user", 0, "when started as root, become this user first")
	late := flags.Bool("late-setup", false, "do nothing before PUT /v1/setup")
	keep := flags.Bool("keep-privileges", false, "let -user get root again with sudo")
	_ = flags.Parse(args)

	if *user != 0 && os.Getuid() == 0 {
		log.Fatal(dropPrivileges(*user, *keep, args)) // only returns if it fails
	}
	handler := newHandler(*workspace)
	if *late {
		handler = &lateSetup{files: filesDirectory, next: handler}
	} else {
		endAfter(*maxLife)
		if err := startRelay(); err != nil {
			log.Fatal(err)
		}
	}
	server := &http.Server{
		Addr:              *listen,
		Handler:           handler,
		ReadHeaderTimeout: 10 * time.Second,
	}
	log.Fatal(server.ListenAndServe())
}

// endAfter is the backstop for a backend that died: the container still ends by itself.
func endAfter(life time.Duration) {
	if life > 0 {
		time.AfterFunc(life, func() {
			log.Print("maximum lifetime reached")
			os.Exit(3)
		})
	}
}

func startRelay() error {
	address := os.Getenv("EPI_PROXY")
	if address == "" {
		return nil
	}
	proxy, err := url.Parse(address)
	if err != nil {
		return errors.New("EPI_PROXY is not an address")
	}
	relay := &http.Server{Addr: relayAddress, Handler: newRelay(proxy), ReadHeaderTimeout: 10 * time.Second}
	go func() { log.Fatal(relay.ListenAndServe()) }()
	return nil
}
