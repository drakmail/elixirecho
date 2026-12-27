// Package common has what both roles share: the formats of keys and envelopes.
//
// It knows nothing about chats or phones, and each role can only open its own envelopes.
package common

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"strconv"
	"strings"
)

// ErrRejected says that a request is wrong. It never says what was in it.
var ErrRejected = errors.New("rejected push request")

const maxEncoded = 8192

// Encode writes Base64URL without padding.
func Encode(data []byte) string {
	return base64.RawURLEncoding.EncodeToString(data)
}

// Decode accepts only the one spelling that Encode would give.
func Decode(text string) ([]byte, error) {
	if text == "" || len(text) > maxEncoded || strings.ContainsAny(text, "\r\n") {
		return nil, ErrRejected
	}
	data, err := base64.RawURLEncoding.Strict().DecodeString(text)
	if err != nil {
		return nil, ErrRejected
	}
	return data, nil
}

// Digest is SHA-256 in hexadecimal digits.
func Digest(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

// IsHex checks for lowercase digits of this length.
func IsHex(text string, length int) bool {
	if len(text) != length {
		return false
	}
	for i := range len(text) {
		if c := text[i]; (c < '0' || c > '9') && (c < 'a' || c > 'f') {
			return false
		}
	}
	return true
}

// AppendQuoted writes a JSON string with as few escapes as possible, like NIP-01 does.
func AppendQuoted(to []byte, text string) ([]byte, error) {
	return jsontext.AppendQuote(to, text)
}

// Lenient takes the last of repeated names, as the servers have always done, see golden.json. Bad UTF-8
// stays in the raw values, and Text rejects it.
var Lenient = json.JoinOptions(jsontext.AllowDuplicateNames(true), jsontext.AllowInvalidUTF8(true))

// Object reads the fields of a JSON object without looking at their values.
func Object(data []byte) (map[string]jsontext.Value, error) {
	var fields map[string]jsontext.Value
	if err := json.Unmarshal(data, &fields, Lenient); err != nil || fields == nil {
		return nil, ErrRejected
	}
	return fields, nil
}

// Text reads a JSON string. Null and other types do not pass.
func Text(value jsontext.Value) (string, error) {
	if value.Kind() != '"' {
		return "", ErrRejected
	}
	text, err := jsontext.AppendUnquote(nil, value)
	if err != nil {
		return "", ErrRejected
	}
	return string(text), nil
}

// Integer reads a JSON number without a fraction or an exponent.
func Integer(value jsontext.Value) (int64, error) {
	if value.Kind() != '0' {
		return 0, ErrRejected
	}
	number, err := strconv.ParseInt(string(value), 10, 64)
	if err != nil {
		return 0, ErrRejected
	}
	return number, nil
}
