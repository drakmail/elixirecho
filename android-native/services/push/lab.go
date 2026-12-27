package main

import (
	"bytes"
	"context"
	"encoding/json/v2"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"sync/atomic"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/gateway"
	"echo/push/internal/watcher"
)

// The lab runs both roles on one computer with throwaway keys. It is not for private talks.

func writeCatalog(out io.Writer, folder string, w, g *common.Keys) error {
	text, err := json.Marshal(common.Catalog{
		Watchers: []common.Public{w.Public}, Gateways: []common.Public{g.Public},
	})
	if err != nil {
		return err
	}
	path := filepath.Join(folder, "catalog.json")
	if err := os.WriteFile(path, text, 0o600); err != nil {
		return err
	}
	fmt.Fprintln(out, "Каталог для вставки в Echo —", path)
	if program, err := exec.LookPath("qrencode"); err == nil {
		qr := filepath.Join(folder, "catalog.png")
		command := exec.Command(program, "-l", "M", "-s", "8", "-o", qr)
		command.Stdin = bytes.NewReader(text)
		if err := command.Run(); err != nil {
			return fmt.Errorf("qrencode failed: %w", err)
		}
		fmt.Fprintln(out, "QR-код для сканирования —", qr)
	}
	return nil
}

// operate connects the two roles without a network between them.
func operate(
	ctx context.Context, out io.Writer, w *watcher.Watcher, g *gateway.Gateway, relays []string,
) error {
	var rejected atomic.Int64
	forward := func(_ context.Context, id, box, code string) error {
		var given *string
		if code != "" {
			given = &code
		}
		if id != g.ID() || g.Accept(box, given, "") != nil {
			rejected.Add(1)
		}
		return nil
	}
	ctx, stop := context.WithCancel(ctx)
	defer stop()
	counted := make(chan struct{})
	go func() {
		defer close(counted)
		last := ""
		tick := time.NewTicker(time.Second)
		defer tick.Stop()
		for {
			stats := g.Stats()
			text := fmt.Sprintf("Чатов %d · FCM принял %d · Ошибок %d",
				w.Chats(), stats.Sent, int64(stats.Failed)+rejected.Load())
			if text != last {
				fmt.Fprintln(out, text)
				last = text
			}
			select {
			case <-ctx.Done():
				return
			case <-tick.C:
			}
		}
	}()
	err := w.Run(ctx, relays, forward)
	stop()
	<-counted
	return err
}

func lab(ctx context.Context, out io.Writer, contact string, relays []string) error {
	fmt.Fprintln(out, "Только для тестов. Один компьютер видит и метки чатов, и адреса доставки.")
	fmt.Fprintln(out, "Не закрывайте окно до отключения уведомлений в Echo. Выход по Ctrl+C.")
	w, err := common.NewKeys(common.RoleWatcher, "LAB - Watcher (same PC)")
	if err != nil {
		return err
	}
	g, err := common.NewKeys(common.RoleGateway, "LAB - Gateway (same PC)")
	if err != nil {
		return err
	}
	deliver, err := gateway.NewGoogle(g, contact, gateway.Direct(), nil)
	if err != nil {
		return err
	}
	sender, err := gateway.New(g, deliver, 2*time.Second, gateway.Capacity)
	if err != nil {
		return err
	}
	defer sender.Close()
	observer, err := watcher.New(w, ":memory:", []string{g.Public.ID}, watcher.Defaults())
	if err != nil {
		return err
	}
	defer observer.Close()
	folder, err := os.MkdirTemp("", "echo-push-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(folder)
	if err := writeCatalog(out, folder, w, g); err != nil {
		return err
	}
	return operate(ctx, out, observer, sender, relays)
}
