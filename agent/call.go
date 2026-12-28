package main

import (
	"flag"
	"fmt"
	"io"
	"net/http"
)

// exitHTTPError is the exit code of "call" when the agent answers with an error.
const exitHTTPError = 22

// call sends one request to the local agent and copies the answer to stdout.
// The body length is given up front because not every way of attaching to a
// container can signal the end of stdin.
func call(args []string, stdin io.Reader, stdout, stderr io.Writer) int {
	flags := flag.NewFlagSet("call", flag.ContinueOnError)
	flags.SetOutput(stderr)
	base := flags.String("url", "http://127.0.0.1:7070", "agent address")
	length := flags.Int64("body-length", 0, "number of body bytes to read from stdin")
	if err := flags.Parse(args); err != nil {
		return 2
	}
	if flags.NArg() != 2 {
		fmt.Fprintln(stderr, "usage: epi-agent call [flags] METHOD PATH")
		return 2
	}

	var body io.Reader = http.NoBody
	if *length > 0 {
		body = io.LimitReader(stdin, *length)
	}
	request, err := http.NewRequest(flags.Arg(0), *base+flags.Arg(1), body)
	if err != nil {
		fmt.Fprintln(stderr, err)
		return 2
	}
	request.ContentLength = *length

	response, err := http.DefaultTransport.RoundTrip(request)
	if err != nil {
		fmt.Fprintln(stderr, err)
		return 1
	}
	defer response.Body.Close()
	if response.StatusCode >= 300 {
		_, _ = io.Copy(stderr, io.LimitReader(response.Body, 4096))
		return exitHTTPError
	}
	if _, err := io.Copy(stdout, response.Body); err != nil {
		fmt.Fprintln(stderr, err)
		return 1
	}
	return 0
}
