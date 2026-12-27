package main

import (
	"errors"
	"fmt"
	"strconv"
	"strings"
)

// The standard package has no options with several values, and the commands are those of push.py.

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
