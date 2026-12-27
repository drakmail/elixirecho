package main

import (
	"errors"
	"fmt"
	"os"
	"slices"
	"strconv"
	"strings"
)

// The standard package has no options with several values, and it does not look for options behind the
// first other argument.

type option struct {
	values   int // how many follow the name
	repeated bool
	required bool
	standard string
}

type arguments struct {
	plain   []string
	options map[string][][]string
}

// usageError makes the program print how to use it.
type usageError struct{ error }

func usage(format string, items ...any) error {
	return usageError{fmt.Errorf(format, items...)}
}

func parse(args []string, plain []string, options map[string]option) (*arguments, error) {
	return parseWith(args, plain, options, nil)
}

// parseWith takes what the command line does not say from the environment.
func parseWith(args, plain []string, options map[string]option, environment map[string]string) (*arguments, error) {
	result := &arguments{options: map[string][][]string{}}
	for len(args) > 0 {
		word := args[0]
		args = args[1:]
		name, isOption := strings.CutPrefix(word, "--")
		if !isOption {
			result.plain = append(result.plain, word)
			continue
		}
		name, value, joined := strings.Cut(name, "=")
		o, known := options[name]
		if !known {
			return nil, usage("unknown option --%s", name)
		}
		if len(result.options[name]) > 0 && !o.repeated {
			return nil, usage("--%s is there twice", name)
		}
		if joined && o.values == 1 {
			args = append([]string{value}, args...)
		} else if joined {
			return nil, usage("--%s needs %d values", name, o.values)
		}
		if len(args) < o.values {
			return nil, usage("--%s needs %d values", name, o.values)
		}
		for _, value := range args[:o.values] {
			if strings.HasPrefix(value, "--") && !joined {
				return nil, usage("--%s needs %d values", name, o.values)
			}
		}
		result.options[name] = append(result.options[name], args[:o.values])
		args = args[o.values:]
	}
	if folder := environment["folder"]; folder != "" && len(result.plain) == 0 && len(plain) == 1 {
		result.plain = []string{folder}
	}
	for name, text := range environment {
		o, known := options[name]
		if !known || text == "" || len(result.options[name]) > 0 {
			continue
		}
		values := []string{text}
		if o.repeated {
			values = strings.Fields(text)
		}
		for _, value := range values {
			result.options[name] = append(result.options[name], []string{value})
		}
	}
	if len(result.plain) > len(plain) {
		return nil, usage("unexpected %q", result.plain[len(plain)])
	}
	if len(result.plain) < len(plain) {
		return nil, usage("%s is missing", plain[len(result.plain)])
	}
	for name, o := range options {
		if len(result.options[name]) > 0 {
			continue
		}
		if o.required {
			return nil, usage("--%s is missing", name)
		}
		if o.standard != "" {
			result.options[name] = [][]string{{o.standard}}
		}
	}
	return result, nil
}

// The settings of a server in a folder can come from the environment, so that a container or a service
// needs no long command. There are no secrets among them, those stay in the folder. The files of
// other operators need the command line.
const prefix = "ECHO_PUSH_"

var settings = []string{
	"folder", "role", "operator", "contact", "host", "port", "jitter", "relay", "socks", "tor", "lists", "command",
}

// readEnvironment refuses names that it does not know, or nobody would notice a slip of the pen.
func readEnvironment(lines []string) (map[string]string, error) {
	found := map[string]string{}
	for _, line := range lines {
		name, value, _ := strings.Cut(line, "=")
		if !strings.HasPrefix(strings.ToUpper(name), strings.TrimSuffix(prefix, "_")) {
			continue
		}
		at := slices.IndexFunc(settings, func(s string) bool { return name == prefix+strings.ToUpper(s) })
		if at < 0 {
			return nil, usage("%s in the environment is not a setting. There are %s%s", name, prefix,
				strings.ToUpper(strings.Join(settings, ", "+prefix)))
		}
		found[settings[at]] = value
	}
	return found, nil
}

// parseServer is for the commands about a server in a folder.
func parseServer(args []string, options map[string]option) (*arguments, error) {
	environment, err := readEnvironment(os.Environ())
	if err != nil {
		return nil, err
	}
	return parseWith(args, []string{"FOLDER"}, options, environment)
}

func (a *arguments) one(name string) string {
	if values := a.options[name]; len(values) > 0 {
		return values[0][0]
	}
	return ""
}

// has is for options without a value.
func (a *arguments) has(name string) bool { return len(a.options[name]) > 0 }

func (a *arguments) all(name string) []string {
	var result []string
	for _, values := range a.options[name] {
		result = append(result, values[0])
	}
	return result
}

func (a *arguments) number(name string, low, high int) (int, error) {
	number, err := strconv.Atoi(a.one(name))
	if err != nil || number < low || number > high {
		return 0, usage("--%s must be from %d to %d", name, low, high)
	}
	return number, nil
}

func isUsage(err error) bool {
	var target usageError
	return errors.As(err, &target)
}
