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
	default:
		usage()
	}
}

func usage() {
	fmt.Fprintln(os.Stderr, "usage: epi-agent serve|call [flags]")
	os.Exit(2)
}

func serve(args []string) {
	flags := flag.NewFlagSet("serve", flag.ExitOnError)
	listen := flags.String("listen", "127.0.0.1:7070", "address to listen on")
	workspace := flags.String("workspace", "/workspace", "project directory")
	maxLife := flags.Duration("max-lifetime", 0, "exit after this long, which stops the container")
	_ = flags.Parse(args)

	if *maxLife > 0 {
		// Backstop for a backend that died: the container still ends by itself.
		time.AfterFunc(*maxLife, func() {
			log.Print("maximum lifetime reached")
			os.Exit(3)
		})
	}
	if address := os.Getenv("EPI_PROXY"); address != "" {
		proxy, err := url.Parse(address)
		if err != nil {
			log.Fatal("EPI_PROXY is not an address")
		}
		relay := &http.Server{Addr: relayAddress, Handler: newRelay(proxy), ReadHeaderTimeout: 10 * time.Second}
		go func() { log.Fatal(relay.ListenAndServe()) }()
	}
	server := &http.Server{
		Addr:              *listen,
		Handler:           newHandler(*workspace),
		ReadHeaderTimeout: 10 * time.Second,
	}
	log.Fatal(server.ListenAndServe())
}
