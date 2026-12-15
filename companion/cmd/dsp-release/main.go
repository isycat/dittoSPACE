// Command dsp-release makes and signs companion release manifests.
//
//	dsp-release keygen                    new signing key into the OS credential store; prints the public key
//	dsp-release pubkey                    prints the public key
//	dsp-release manifest -version V -build N -assets H -base URL file=platform…  > latest.json
//	dsp-release sign latest.json          writes latest.json.sig
//	dsp-release assets                    prints the hash of the built-in integration files
//
// The private key lives only in the OS credential store (service
// "dittoSPACE release signing"), or comes from the DSP_RELEASE_KEY
// environment variable (base64 seed, e.g. piped from Secret Manager). It is
// never written to a file.
package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"github.com/zalando/go-keyring"

	"github.com/isycat/dittoSPACE/companion/internal/connect"
	"github.com/isycat/dittoSPACE/companion/internal/update"
)

const (
	service = "dittoSPACE release signing"
	user    = "ed25519-seed"
)

func main() {
	if len(os.Args) < 2 {
		usage()
	}
	var err error
	switch os.Args[1] {
	case "keygen":
		err = keygen()
	case "pubkey":
		var k ed25519.PrivateKey
		if k, err = loadKey(); err == nil {
			fmt.Println(base64.StdEncoding.EncodeToString(k.Public().(ed25519.PublicKey)))
		}
	case "assets":
		fmt.Println(connect.AssetsHash(connect.Assets()))
	case "manifest":
		err = manifest(os.Args[2:])
	case "sign":
		if len(os.Args) != 3 {
			usage()
		}
		err = sign(os.Args[2])
	default:
		usage()
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "dsp-release:", err)
		os.Exit(1)
	}
}

func usage() {
	fmt.Fprintln(os.Stderr, "usage: dsp-release keygen | pubkey | manifest … | sign latest.json")
	os.Exit(2)
}

func keygen() error {
	if _, err := keyring.Get(service, user); err == nil {
		return errors.New("a signing key already exists in the credential store; refusing to replace it")
	}
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return err
	}
	if err := keyring.Set(service, user, base64.StdEncoding.EncodeToString(priv.Seed())); err != nil {
		return fmt.Errorf("credential store: %w", err)
	}
	fmt.Println(base64.StdEncoding.EncodeToString(pub))
	return nil
}

func loadKey() (ed25519.PrivateKey, error) {
	s := os.Getenv("DSP_RELEASE_KEY")
	if s == "" {
		var err error
		if s, err = keyring.Get(service, user); err != nil {
			return nil, fmt.Errorf("no signing key (run keygen, or set DSP_RELEASE_KEY): %w", err)
		}
	}
	seed, err := base64.StdEncoding.DecodeString(strings.TrimSpace(s))
	if err != nil || len(seed) != ed25519.SeedSize {
		return nil, errors.New("signing key is not a base64 ed25519 seed")
	}
	return ed25519.NewKeyFromSeed(seed), nil
}

func sign(path string) error {
	k, err := loadKey()
	if err != nil {
		return err
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	var m update.Manifest
	if err := json.Unmarshal(raw, &m); err != nil || m.Build == 0 || len(m.Files) == 0 {
		return errors.New(path + " is not a release manifest")
	}
	sig := base64.StdEncoding.EncodeToString(ed25519.Sign(k, raw))
	return os.WriteFile(path+".sig", []byte(sig+"\n"), 0o644)
}

func manifest(args []string) error {
	fs := flag.NewFlagSet("manifest", flag.ExitOnError)
	version := fs.String("version", "", "version")
	build := fs.Int64("build", 0, "build number (unix seconds)")
	assets := fs.String("assets", "", "integration assets hash")
	base := fs.String("base", "", "URL the files are downloaded from (file names appended)")
	_ = fs.Parse(args)
	if *version == "" || *build == 0 || *base == "" || fs.NArg() == 0 {
		return errors.New("manifest needs -version, -build, -base and file=platform pairs")
	}
	m := update.Manifest{Version: *version, Build: *build, Assets: *assets, Files: map[string]update.File{}}
	for _, a := range fs.Args() {
		file, plat, ok := strings.Cut(a, "=")
		if !ok {
			return fmt.Errorf("%q: want file=platform", a)
		}
		b, err := os.ReadFile(file)
		if err != nil {
			return err
		}
		sum := sha256.Sum256(b)
		m.Files[plat] = update.File{URL: strings.TrimRight(*base, "/") + "/" + filepath.Base(file),
			SHA256: hex.EncodeToString(sum[:]), Size: int64(len(b))}
	}
	out, err := json.MarshalIndent(m, "", "  ")
	if err != nil {
		return err
	}
	_, err = os.Stdout.Write(append(out, '\n'))
	return err
}
