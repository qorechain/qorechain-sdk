package authenticator

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/pqc"
)

type pqcVectorKey struct {
	Rule            PQCKeyRule `json:"rule"`
	Generation      int        `json:"generation"`
	Seed            string     `json:"seed"`
	PublicKeyPrefix string     `json:"publicKeyPrefix"`
	PublicKeySha256 string     `json:"publicKeySha256"`
}

type pqcVectorCase struct {
	Name          string         `json:"name"`
	AddressKind   string         `json:"addressKind"`
	Phrase        string         `json:"phrase"`
	AccountIndex  uint32         `json:"accountIndex"`
	Address       string         `json:"address"`
	AddressInputs []string       `json:"addressInputs"`
	Keys          []pqcVectorKey `json:"keys"`
}

// The one vector file every SDK language reads.
const pqcRulesVectorPath = "../../../../test-vectors/pqc-derivation-rules.json"

var (
	pqcVectorsOnce sync.Once
	pqcVectors     []pqcVectorCase
	pqcVectorsErr  error
)

func loadPQCVectors(t *testing.T) []pqcVectorCase {
	t.Helper()
	pqcVectorsOnce.Do(func() {
		raw, err := os.ReadFile(pqcRulesVectorPath)
		if err != nil {
			pqcVectorsErr = err
			return
		}
		var f struct {
			Cases []pqcVectorCase `json:"cases"`
		}
		pqcVectorsErr = json.Unmarshal(raw, &f)
		pqcVectors = f.Cases
	})
	if pqcVectorsErr != nil {
		t.Fatalf("read %s: %v", pqcRulesVectorPath, pqcVectorsErr)
	}
	if len(pqcVectors) == 0 {
		t.Fatal("no vector cases")
	}
	return pqcVectors
}

func pqcCase(t *testing.T, name string) pqcVectorCase {
	t.Helper()
	for _, c := range loadPQCVectors(t) {
		if c.Name == name {
			return c
		}
	}
	t.Fatalf("no vector case %q", name)
	return pqcVectorCase{}
}

func pkSha(pk []byte) string { s := sha256.Sum256(pk); return hex.EncodeToString(s[:]) }

func mustKP(t *testing.T) func(pqc.Keypair, error) pqc.Keypair {
	t.Helper()
	return func(kp pqc.Keypair, err error) pqc.Keypair {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
		return kp
	}
}

// ---- spec literals ----

func TestPQCRulesSpecVectors(t *testing.T) {
	spec := pqcCase(t, "spec-24-word")
	n0 := mustKP(t)(DerivePQCPathRule(spec.Address, spec.Phrase, 0, 0))
	if got := hex.EncodeToString(n0.PublicKey[:16]); got != "cca02668df442156df6aefdc861adec2" {
		t.Fatalf("path 0 prefix %s", got)
	}
	if got := pkSha(n0.PublicKey); got != "6e3abda4323844c217a63c7a3893aa8e9ab3227b7c4bd32ef208cdd08599c722" {
		t.Fatalf("path 0 sha %s", got)
	}
	n1 := mustKP(t)(DerivePQCPathRule(spec.Address, spec.Phrase, 0, 1))
	if got := hex.EncodeToString(n1.PublicKey[:16]); got != "7966f79915e00c211cab80039c4b622c" {
		t.Fatalf("path 1 prefix %s", got)
	}
	if got := pkSha(n1.PublicKey); got != "0d68838756ea98e46a8f770d36b7a052836846325de131c2b12a5cee2896e102" {
		t.Fatalf("path 1 sha %s", got)
	}
	node, err := PQCPathRuleNodeKey(spec.Phrase, 0)
	if err != nil {
		t.Fatal(err)
	}
	for n, want := range []string{"f2d8ef6d4440d2378614b4b75a392d5c", "f406c8302b769a026436cbd6797f0c83"} {
		seed, err := pathRuleSeed(spec.Address, node, n)
		if err != nil {
			t.Fatal(err)
		}
		if got := hex.EncodeToString(seed[:16]); got != want {
			t.Fatalf("path %d seed %s, want %s", n, got, want)
		}
	}
}

func TestPQCPhraseRuleGen0IsCanonicalVector(t *testing.T) {
	c := pqcCase(t, "sdk-12-word")
	kp := mustKP(t)(DerivePQCPhraseRule(c.Address, c.Phrase, 0))
	if got := pkSha(kp.PublicKey); got != "3d7bd2b98be09288b43a2fa18049789782d35c408f93099724417249707d1585" {
		t.Fatalf("phrase 0 sha %s", got)
	}
	canon := mustKP(t)(DerivePQCCanonical(c.Address, c.Phrase))
	if !bytes.Equal(kp.PublicKey, canon.PublicKey) {
		t.Fatal("phrase rule generation 0 differs from DerivePQCCanonical")
	}
}

func TestPQCPathRuleHDPath(t *testing.T) {
	for i, want := range map[uint32]string{0: "m/44'/118'/0'/20561'/0'", 7: "m/44'/118'/0'/20561'/7'"} {
		got, err := PQCPathRuleHDPath(i)
		if err != nil || got != want {
			t.Fatalf("PQCPathRuleHDPath(%d) = %q, %v", i, got, err)
		}
	}
	if _, err := PQCPathRuleHDPath(1 << 31); err == nil {
		t.Fatal("index 2^31 accepted")
	}
}

// ---- shared vector file ----

func TestPQCRulesSharedVectors(t *testing.T) {
	for _, c := range loadPQCVectors(t) {
		c := c
		for _, k := range c.Keys {
			k := k
			t.Run(fmt.Sprintf("%s/%s-%d", c.Name, k.Rule, k.Generation), func(t *testing.T) {
				seed, err := hex.DecodeString(k.Seed)
				if err != nil {
					t.Fatal(err)
				}
				fromSeed := mustKP(t)(pqcFromSeed(seed))
				if got := hex.EncodeToString(fromSeed.PublicKey[:16]); got != k.PublicKeyPrefix {
					t.Fatalf("prefix %s, want %s", got, k.PublicKeyPrefix)
				}
				if got := pkSha(fromSeed.PublicKey); got != k.PublicKeySha256 {
					t.Fatalf("sha %s, want %s", got, k.PublicKeySha256)
				}
				for _, input := range c.AddressInputs {
					// The seed itself, per rule.
					var got []byte
					switch k.Rule {
					case PQCRulePhrase:
						got, err = phraseRuleSeed(input, c.Phrase, k.Generation)
					case PQCRulePath:
						var node []byte
						if node, err = PQCPathRuleNodeKey(c.Phrase, c.AccountIndex); err == nil {
							got, err = pathRuleSeed(input, node, k.Generation)
						}
					case PQCRuleLegacy:
						got = shake256([]byte(c.Phrase), 32)
					case PQCRuleRawSpelling:
						var cosmos string
						if cosmos, err = toCosmos(input); err == nil {
							if k.Generation == 0 {
								got = shake256([]byte("qorechain:pqc:v1|"+cosmos+"|"+c.Phrase), 32)
							} else {
								got = shake256([]byte(fmt.Sprintf("qorechain:pqc:rotate:v1|%s|%d|%s", cosmos, k.Generation, c.Phrase)), 32)
							}
						}
					default:
						t.Fatalf("unknown rule %q in the vector file", k.Rule)
					}
					if err != nil {
						t.Fatalf("%s: %v", input, err)
					}
					if hex.EncodeToString(got) != k.Seed {
						t.Fatalf("%s: seed %x, want %s", input, got, k.Seed)
					}
					kp := mustKP(t)(DerivePQCKeyByRule(input, c.Phrase, PQCKeyRuleMatch{Rule: k.Rule, Generation: k.Generation}, c.AccountIndex))
					if got := pkSha(kp.PublicKey); got != k.PublicKeySha256 {
						t.Fatalf("%s: DerivePQCKeyByRule sha %s, want %s", input, got, k.PublicKeySha256)
					}
				}
			})
		}
	}
}

func TestPQCPathRuleFromNodeKeyEqualsFromPhrase(t *testing.T) {
	spec := pqcCase(t, "spec-24-word")
	node, err := PQCPathRuleNodeKey(spec.Phrase, 0)
	if err != nil {
		t.Fatal(err)
	}
	a := mustKP(t)(DerivePQCPathRuleFromNodeKey(spec.Address, node, 1))
	b := mustKP(t)(DerivePQCPathRule(spec.Address, spec.Phrase, 0, 1))
	if !bytes.Equal(a.PublicKey, b.PublicKey) {
		t.Fatal("node-key path rule differs from phrase path rule")
	}
}

func TestPQCRulesCanonicalPhraseAndLegacyAsGiven(t *testing.T) {
	spec := pqcCase(t, "spec-24-word")
	typed := "  " + strings.ReplaceAll(strings.ToUpper(spec.Phrase), " ", "   ") + " "
	a := mustKP(t)(DerivePQCPhraseRule(spec.Address, typed, 3))
	b := mustKP(t)(DerivePQCPhraseRule(spec.Address, spec.Phrase, 3))
	if !bytes.Equal(a.PublicKey, b.PublicKey) {
		t.Fatal("phrase rule does not canonicalise the phrase")
	}
	a = mustKP(t)(DerivePQCPathRule(spec.Address, typed, 0, 2))
	b = mustKP(t)(DerivePQCPathRule(spec.Address, spec.Phrase, 0, 2))
	if !bytes.Equal(a.PublicKey, b.PublicKey) {
		t.Fatal("path rule does not canonicalise the phrase")
	}
	a = mustKP(t)(DerivePQCKeyByRule(spec.Address, typed, PQCKeyRuleMatch{Rule: PQCRuleLegacy}, 0))
	b = mustKP(t)(DerivePQCLegacy(typed))
	if !bytes.Equal(a.PublicKey, b.PublicKey) {
		t.Fatal("legacy key is not over the phrase as given")
	}
}

func TestPQCRulesRefuseBadInput(t *testing.T) {
	spec := pqcCase(t, "spec-24-word")
	if _, err := DerivePQCPhraseRule(spec.Address, spec.Phrase, 33); err == nil || !strings.Contains(err.Error(), "generation") {
		t.Fatalf("generation 33: %v", err)
	}
	if _, err := DerivePQCPhraseRule(spec.Address, spec.Phrase, -1); err == nil || !strings.Contains(err.Error(), "generation") {
		t.Fatalf("generation -1: %v", err)
	}
	if _, err := DerivePQCPathRule(spec.Address, spec.Phrase, 0, 33); err == nil || !strings.Contains(err.Error(), "generation") {
		t.Fatalf("path generation 33: %v", err)
	}
	if _, err := DerivePQCKeyByRule(spec.Address, spec.Phrase, PQCKeyRuleMatch{Rule: PQCRuleLegacy, Generation: 1}, 0); err == nil {
		t.Fatal("legacy generation 1 accepted")
	}
	if _, err := DerivePQCKeyByRule(spec.Address, spec.Phrase, PQCKeyRuleMatch{Rule: PQCRuleRawSpelling, Generation: 33}, 0); err == nil {
		t.Fatal("raw-spelling generation 33 accepted")
	}
	if _, err := DerivePQCKeyByRule(spec.Address, spec.Phrase, PQCKeyRuleMatch{Rule: "bogus"}, 0); err == nil {
		t.Fatal("unknown rule accepted")
	}
	if _, err := DerivePQCPathRule(spec.Address, "abandon abandon abandon", 0, 0); err == nil || !strings.Contains(err.Error(), "invalid mnemonic") {
		t.Fatalf("bad phrase: %v", err)
	}
	if _, err := DerivePQCPathRuleFromNodeKey(spec.Address, make([]byte, 31), 0); err == nil || !strings.Contains(err.Error(), "32 bytes") {
		t.Fatalf("31-byte node key: %v", err)
	}
	if _, err := DerivePQCPathRule(spec.Address, spec.Phrase, 1<<31, 0); err == nil {
		t.Fatal("account index 2^31 accepted")
	}
}

func TestPQCKeySearchOrder(t *testing.T) {
	order := PQCKeySearchOrder()
	if len(order) != 100 {
		t.Fatalf("len %d", len(order))
	}
	checks := map[int]PQCKeyRuleMatch{
		0:  {PQCRulePhrase, 0},
		32: {PQCRulePhrase, 32},
		33: {PQCRulePath, 0},
		65: {PQCRulePath, 32},
		66: {PQCRuleLegacy, 0},
		67: {PQCRuleRawSpelling, 0},
		68: {PQCRuleRawSpelling, 1},
		99: {PQCRuleRawSpelling, 32},
	}
	for i, want := range checks {
		if order[i] != want {
			t.Fatalf("order[%d] = %+v, want %+v", i, order[i], want)
		}
	}
}

// ---- resolver (httptest REST) ----

// restServing serves {"found":false} when registered is nil, else the key.
func restServing(t *testing.T, registered []byte, calls *[]string) *httptest.Server {
	t.Helper()
	var mu sync.Mutex
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		if calls != nil {
			*calls = append(*calls, r.URL.Path)
		}
		mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		if registered == nil {
			_, _ = w.Write([]byte(`{"found":false}`))
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"found":   true,
			"account": map[string]any{"public_key": base64.StdEncoding.EncodeToString(registered), "algorithm_id": 1},
		})
	}))
	t.Cleanup(srv.Close)
	return srv
}

func TestResolvePQCKeyFindsEachRule(t *testing.T) {
	spec := pqcCase(t, "spec-24-word")
	targets := []PQCKeyRuleMatch{
		{PQCRulePhrase, 0}, {PQCRulePhrase, 1}, {PQCRulePhrase, 32},
		{PQCRulePath, 0}, {PQCRulePath, 1}, {PQCRulePath, 32},
		{PQCRuleLegacy, 0},
	}
	for _, target := range targets {
		target := target
		t.Run(fmt.Sprintf("%s-%d", target.Rule, target.Generation), func(t *testing.T) {
			registered := mustKP(t)(DerivePQCKeyByRule(spec.Address, spec.Phrase, target, 0)).PublicKey
			var calls []string
			srv := restServing(t, registered, &calls)
			got, err := ResolvePQCKey(context.Background(), spec.Address, spec.Phrase, ResolvePQCKeyOptions{REST: srv.URL + "/"})
			if err != nil {
				t.Fatal(err)
			}
			if got.Rule != target.Rule || got.Generation != target.Generation {
				t.Fatalf("got %s %d", got.Rule, got.Generation)
			}
			if !bytes.Equal(got.Keypair.PublicKey, registered) {
				t.Fatal("returned keypair is not the registered key")
			}
			if len(calls) != 1 || calls[0] != "/qorechain/pqc/v1/account/"+spec.Address {
				t.Fatalf("calls %v", calls)
			}
		})
	}
}

func TestResolvePQCKeyReads0xAsQor1(t *testing.T) {
	spec := pqcCase(t, "spec-24-word")
	registered := mustKP(t)(DerivePQCPathRule(spec.Address, spec.Phrase, 0, 2)).PublicKey
	var calls []string
	srv := restServing(t, registered, &calls)
	got, err := ResolvePQCKey(context.Background(), spec.AddressInputs[2], spec.Phrase, ResolvePQCKeyOptions{REST: srv.URL})
	if err != nil {
		t.Fatal(err)
	}
	if got.Rule != PQCRulePath || got.Generation != 2 {
		t.Fatalf("got %s %d", got.Rule, got.Generation)
	}
	if calls[0] != "/qorechain/pqc/v1/account/"+spec.Address {
		t.Fatalf("requested %s", calls[0])
	}
}

func TestResolvePQCKeyAccountIndex(t *testing.T) {
	c := pqcCase(t, "spec-24-word-index-1")
	var want string
	for _, k := range c.Keys {
		if k.Rule == PQCRulePath && k.Generation == 5 {
			want = k.PublicKeySha256
		}
	}
	registered := mustKP(t)(DerivePQCPathRule(c.Address, c.Phrase, 1, 5)).PublicKey
	if pkSha(registered) != want {
		t.Fatal("index 1 path 5 differs from the vector")
	}
	srv := restServing(t, registered, nil)
	got, err := ResolvePQCKey(context.Background(), c.Address, c.Phrase, ResolvePQCKeyOptions{REST: srv.URL, AccountIndex: 1})
	if err != nil {
		t.Fatal(err)
	}
	if got.Rule != PQCRulePath || got.Generation != 5 {
		t.Fatalf("got %s %d", got.Rule, got.Generation)
	}
	_, err = ResolvePQCKey(context.Background(), c.Address, c.Phrase, ResolvePQCKeyOptions{REST: srv.URL, AccountIndex: 0})
	var nf *PQCKeyNotFoundError
	if !errors.As(err, &nf) || nf.Reason != PQCKeyNoMatch {
		t.Fatalf("index 0: %v", err)
	}
	var mm *PQCAccountIndexMismatchError
	if !errors.As(err, &mm) || !errors.Is(err, ErrPQCAccountIndexMismatch) {
		t.Fatalf("index 0 is not an account index mismatch: %v", err)
	}
}

func TestResolvePQCKeyEveryVectorKey(t *testing.T) {
	for _, c := range loadPQCVectors(t) {
		for _, k := range c.Keys {
			if k.Rule == PQCRulePath && c.AddressKind != "cosmos" && c.AddressKind != "eth-style" {
				t.Fatalf("%s: path key for address kind %q", c.Name, c.AddressKind)
			}
			seed, _ := hex.DecodeString(k.Seed)
			registered := mustKP(t)(pqcFromSeed(seed)).PublicKey
			for _, input := range c.AddressInputs {
				got, err := ResolvePQCKeyOffline(input, c.Phrase, registered, ResolvePQCKeyOfflineOptions{AccountIndex: c.AccountIndex})
				if err != nil || got.Rule != k.Rule || got.Generation != k.Generation {
					t.Fatalf("%s %s %d from %s: %+v %v", c.Name, k.Rule, k.Generation, input, got, err)
				}
			}
		}
	}
}

func TestResolvePQCKeyPathRuleOnlyForM44118Addresses(t *testing.T) {
	// sdk-12-word's address is the eth-native m/44'/60'/0'/0/0 address: rule 2 is not defined for it.
	eth := pqcCase(t, "sdk-12-word")
	if eth.AddressKind != "eth-native" {
		t.Fatalf("address kind %q", eth.AddressKind)
	}
	offSpec := mustKP(t)(DerivePQCPathRule(eth.Address, eth.Phrase, 0, 0)).PublicKey
	_, err := ResolvePQCKeyOffline(eth.Address, eth.Phrase, offSpec, ResolvePQCKeyOfflineOptions{})
	var nf *PQCKeyNotFoundError
	if !errors.As(err, &nf) || errors.Is(err, ErrPQCAccountIndexMismatch) || nf.Kind() != KindPQCKeyNotFound {
		t.Fatalf("off-spec path key: %v", err)
	}
	// Both forms of the m/44'/118'/0'/0/0 address find the path rule, also from a 0x input.
	for _, name := range []string{"sdk-12-word-cosmos", "sdk-12-word-eth-style"} {
		c := pqcCase(t, name)
		registered := mustKP(t)(DerivePQCPathRule(c.Address, c.Phrase, 0, 1)).PublicKey
		for _, input := range c.AddressInputs {
			var calls []string
			srv := restServing(t, registered, &calls)
			got, err := ResolvePQCKey(context.Background(), input, c.Phrase, ResolvePQCKeyOptions{REST: srv.URL})
			if err != nil || got.Rule != PQCRulePath || got.Generation != 1 {
				t.Fatalf("%s from %s: %+v %v", name, input, got, err)
			}
			if calls[0] != "/qorechain/pqc/v1/account/"+c.Address {
				t.Fatalf("requested %s", calls[0])
			}
		}
	}
}

func TestResolvePQCKeyAccountIndexMismatch(t *testing.T) {
	c := pqcCase(t, "spec-24-word-index-1")
	other := mustKP(t)(pqcFromSeed(bytes.Repeat([]byte{5}, 32))).PublicKey
	srv := restServing(t, other, nil)
	_, err := ResolvePQCKey(context.Background(), c.Address, c.Phrase, ResolvePQCKeyOptions{REST: srv.URL})
	var mm *PQCAccountIndexMismatchError
	if !errors.As(err, &mm) || !errors.Is(err, ErrPQCAccountIndexMismatch) || !errors.Is(err, ErrPQCKeyNotFound) {
		t.Fatalf("err %v", err)
	}
	if mm.Kind() != "pqc_account_index_mismatch" || mm.Address != c.Address || mm.AccountIndex != 0 {
		t.Fatalf("%+v kind %s", mm, mm.Kind())
	}
	if !strings.Contains(err.Error(), "account index 0") || strings.Contains(err.Error(), "abandon") {
		t.Fatalf("message %q", err.Error())
	}
	// At the right index it is a plain no-match.
	_, err = ResolvePQCKey(context.Background(), c.Address, c.Phrase, ResolvePQCKeyOptions{REST: srv.URL, AccountIndex: 1})
	if !errors.Is(err, ErrPQCKeyNotFound) || errors.Is(err, ErrPQCAccountIndexMismatch) {
		t.Fatalf("index 1: %v", err)
	}
	// An eth-native m/44'/60'/0'/0/i address at its index is a plain no-match too.
	eth := pqcCase(t, "sdk-12-word")
	_, err = ResolvePQCKeyOffline(eth.Address, eth.Phrase, other, ResolvePQCKeyOfflineOptions{})
	if !errors.Is(err, ErrPQCKeyNotFound) || errors.Is(err, ErrPQCAccountIndexMismatch) {
		t.Fatalf("eth-native: %v", err)
	}
	// The phrase rule does not depend on the index: its keys are still found.
	r1 := mustKP(t)(DerivePQCPhraseRule(c.Address, c.Phrase, 3)).PublicKey
	got, err := ResolvePQCKeyOffline(c.Address, c.Phrase, r1, ResolvePQCKeyOfflineOptions{})
	if err != nil || got.Rule != PQCRulePhrase || got.Generation != 3 {
		t.Fatalf("phrase 3 at index 0: %+v %v", got, err)
	}
}

func TestResolvePQCKeyNoMatch(t *testing.T) {
	spec := pqcCase(t, "spec-24-word")
	other := mustKP(t)(pqcFromSeed(bytes.Repeat([]byte{7}, 32))).PublicKey
	srv := restServing(t, other, nil)
	_, err := ResolvePQCKey(context.Background(), spec.Address, spec.Phrase, ResolvePQCKeyOptions{REST: srv.URL})
	var nf *PQCKeyNotFoundError
	if !errors.As(err, &nf) {
		t.Fatalf("err %v", err)
	}
	if !errors.Is(err, ErrPQCKeyNotFound) {
		t.Fatal("errors.Is(ErrPQCKeyNotFound) is false")
	}
	if nf.Reason != PQCKeyNoMatch || nf.Kind() != "pqc_key_not_found" || nf.Address != spec.Address {
		t.Fatalf("%+v kind %s", nf, nf.Kind())
	}
	if strings.Contains(err.Error(), "abandon") || strings.Contains(err.Error(), spec.Phrase) {
		t.Fatal("the message contains the phrase")
	}
}

func TestResolvePQCKeyNotRegistered(t *testing.T) {
	spec := pqcCase(t, "spec-24-word")
	srv := restServing(t, nil, nil)
	_, err := ResolvePQCKey(context.Background(), spec.Address, spec.Phrase, ResolvePQCKeyOptions{REST: srv.URL})
	var nf *PQCKeyNotFoundError
	if !errors.As(err, &nf) || nf.Reason != PQCKeyNotRegistered || !errors.Is(err, ErrPQCKeyNotFound) {
		t.Fatalf("err %v", err)
	}
	if strings.Contains(err.Error(), "abandon") {
		t.Fatal("the message contains the phrase")
	}
}

func TestResolvePQCKeyUnreadableRetriedOnce(t *testing.T) {
	spec := pqcCase(t, "spec-24-word")
	for name, handler := range map[string]http.HandlerFunc{
		"http-502":   func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusBadGateway) },
		"no-found":   func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte(`{}`)) },
		"found-null": func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte(`{"found":null}`)) },
		"no-key":     func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte(`{"found":true,"account":{}}`)) },
		"bad-key": func(w http.ResponseWriter, _ *http.Request) {
			_, _ = w.Write([]byte(`{"found":true,"account":{"public_key":"!!"}}`))
		},
		"not-json": func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte(`<html>`)) },
	} {
		handler := handler
		t.Run(name, func(t *testing.T) {
			var mu sync.Mutex
			n := 0
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				mu.Lock()
				n++
				mu.Unlock()
				handler(w, r)
			}))
			defer srv.Close()
			_, err := ResolvePQCKey(context.Background(), spec.Address, spec.Phrase, ResolvePQCKeyOptions{REST: srv.URL})
			if err == nil || !strings.Contains(err.Error(), "cannot read the registered PQC key") {
				t.Fatalf("err %v", err)
			}
			if errors.Is(err, ErrPQCKeyNotFound) {
				t.Fatal("an unreadable answer was read as not found")
			}
			if n != 2 {
				t.Fatalf("%d requests, want 2", n)
			}
		})
	}
}

func TestResolvePQCKeyCache(t *testing.T) {
	spec := pqcCase(t, "spec-24-word")
	cache := NewPQCKeyRuleMemoryCache()
	registered := mustKP(t)(DerivePQCPathRule(spec.Address, spec.Phrase, 0, 4)).PublicKey
	srv := restServing(t, registered, nil)
	if _, err := ResolvePQCKey(context.Background(), spec.Address, spec.Phrase, ResolvePQCKeyOptions{REST: srv.URL, Cache: cache}); err != nil {
		t.Fatal(err)
	}
	if m, ok := cache.Get(spec.Address); !ok || m != (PQCKeyRuleMatch{PQCRulePath, 4}) {
		t.Fatalf("cache %+v %v", m, ok)
	}

	// The cached match is tried first: a cache that records every Get and
	// points at a match the default order would reach late still resolves.
	rec := &recordingCache{inner: cache}
	got, err := ResolvePQCKeyOffline(spec.Address, spec.Phrase, registered, ResolvePQCKeyOfflineOptions{Cache: rec})
	if err != nil || got.Rule != PQCRulePath || got.Generation != 4 || rec.gets != 1 {
		t.Fatalf("cached resolve %+v %v gets %d", got, err, rec.gets)
	}

	// A stale entry (the key was rotated) is replaced after the full search.
	rotated := mustKP(t)(DerivePQCPhraseRule(spec.Address, spec.Phrase, 1)).PublicKey
	got, err = ResolvePQCKeyOffline(spec.Address, spec.Phrase, rotated, ResolvePQCKeyOfflineOptions{Cache: cache})
	if err != nil || got.Rule != PQCRulePhrase || got.Generation != 1 {
		t.Fatalf("stale: %+v %v", got, err)
	}
	if m, _ := cache.Get(spec.Address); m != (PQCKeyRuleMatch{PQCRulePhrase, 1}) {
		t.Fatalf("cache not replaced: %+v", m)
	}

	// Malformed entries are ignored.
	for _, bad := range []PQCKeyRuleMatch{{PQCRulePath, 99}, {"bogus", 0}, {PQCRuleLegacy, 3}, {PQCRulePhrase, -1}} {
		cache.Set(spec.Address, bad)
		got, err = ResolvePQCKeyOffline(spec.Address, spec.Phrase, rotated, ResolvePQCKeyOfflineOptions{Cache: cache})
		if err != nil || got.Rule != PQCRulePhrase || got.Generation != 1 {
			t.Fatalf("malformed %+v: %+v %v", bad, got, err)
		}
		if m, _ := cache.Get(spec.Address); m != (PQCKeyRuleMatch{PQCRulePhrase, 1}) {
			t.Fatalf("malformed %+v not replaced: %+v", bad, m)
		}
	}

	// The cache is keyed by the lower-case qor1 form, whatever the input.
	cache2 := NewPQCKeyRuleMemoryCache()
	if _, err := ResolvePQCKeyOffline(spec.AddressInputs[2], spec.Phrase, rotated, ResolvePQCKeyOfflineOptions{Cache: cache2}); err != nil {
		t.Fatal(err)
	}
	if _, ok := cache2.Get(spec.Address); !ok {
		t.Fatal("cache not keyed by the qor1 address")
	}
}

type recordingCache struct {
	inner   PQCKeyRuleCache
	gets    int
	deleted []string
}

func (c *recordingCache) Get(a string) (PQCKeyRuleMatch, bool) { c.gets++; return c.inner.Get(a) }
func (c *recordingCache) Set(a string, m PQCKeyRuleMatch)      { c.inner.Set(a, m) }
func (c *recordingCache) Delete(a string)                      { c.deleted = append(c.deleted, a); c.inner.Delete(a) }

func TestResolvePQCKeyCacheDropsEntryWhenRegisteredKeyDiffers(t *testing.T) {
	spec := pqcCase(t, "spec-24-word")
	rec := &recordingCache{inner: NewPQCKeyRuleMemoryCache()}
	gen0 := mustKP(t)(DerivePQCPhraseRule(spec.Address, spec.Phrase, 0)).PublicKey
	if _, err := ResolvePQCKeyOffline(spec.Address, spec.Phrase, gen0, ResolvePQCKeyOfflineOptions{Cache: rec}); err != nil {
		t.Fatal(err)
	}
	// Same registered key: kept, nothing dropped.
	if _, err := ResolvePQCKeyOffline(spec.Address, spec.Phrase, gen0, ResolvePQCKeyOfflineOptions{Cache: rec}); err != nil {
		t.Fatal(err)
	}
	if len(rec.deleted) != 0 {
		t.Fatalf("dropped %v for an unchanged key", rec.deleted)
	}
	// The key on chain moved to generation 2: dropped, then the new match stored.
	gen2 := mustKP(t)(DerivePQCPhraseRule(spec.Address, spec.Phrase, 2)).PublicKey
	got, err := ResolvePQCKeyOffline(spec.Address, spec.Phrase, gen2, ResolvePQCKeyOfflineOptions{Cache: rec})
	if err != nil || got.Rule != PQCRulePhrase || got.Generation != 2 {
		t.Fatalf("rotated: %+v %v", got, err)
	}
	if len(rec.deleted) != 1 || rec.deleted[0] != spec.Address {
		t.Fatalf("deleted %v, want [%s]", rec.deleted, spec.Address)
	}
	if m, _ := rec.inner.Get(spec.Address); m != (PQCKeyRuleMatch{PQCRulePhrase, 2}) {
		t.Fatalf("cache %+v", m)
	}

	// No candidate matches: no entry is left.
	other := mustKP(t)(pqcFromSeed(bytes.Repeat([]byte{9}, 32))).PublicKey
	if _, err := ResolvePQCKeyOffline(spec.Address, spec.Phrase, other, ResolvePQCKeyOfflineOptions{Cache: rec}); err == nil {
		t.Fatal("want no-match")
	}
	if _, ok := rec.inner.Get(spec.Address); ok {
		t.Fatal("entry left after no-match")
	}

	// The account no longer has a registered key: no entry is left.
	rec.inner.Set(spec.Address, PQCKeyRuleMatch{PQCRulePhrase, 0})
	srv := restServing(t, nil, nil)
	var nf *PQCKeyNotFoundError
	if _, err := ResolvePQCKey(context.Background(), spec.Address, spec.Phrase, ResolvePQCKeyOptions{REST: srv.URL, Cache: rec}); !errors.As(err, &nf) || nf.Reason != PQCKeyNotRegistered {
		t.Fatalf("want not-registered, got %v", err)
	}
	if _, ok := rec.inner.Get(spec.Address); ok {
		t.Fatal("entry left after not-registered")
	}
}

func TestResolvePQCKeyOffline(t *testing.T) {
	spec := pqcCase(t, "spec-24-word")
	registered := mustKP(t)(DerivePQCLegacy(spec.Phrase)).PublicKey
	got, err := ResolvePQCKeyOffline(spec.Address, spec.Phrase, registered, ResolvePQCKeyOfflineOptions{})
	if err != nil || got.Rule != PQCRuleLegacy || got.Generation != 0 {
		t.Fatalf("%+v %v", got, err)
	}
	_, err = ResolvePQCKeyOffline(spec.Address, spec.Phrase, make([]byte, 2592), ResolvePQCKeyOfflineOptions{})
	var nf *PQCKeyNotFoundError
	if !errors.As(err, &nf) || nf.Reason != PQCKeyNoMatch {
		t.Fatalf("err %v", err)
	}
	if _, err := ResolvePQCKeyOffline(spec.Address, "abandon abandon abandon", registered, ResolvePQCKeyOfflineOptions{}); err == nil || errors.Is(err, ErrPQCKeyNotFound) {
		t.Fatalf("bad phrase: %v", err)
	}
}

func TestNextPQCKeyRotation(t *testing.T) {
	spec := pqcCase(t, "spec-24-word")
	for in, want := range map[PQCKeyRuleMatch]PQCKeyRuleMatch{
		{PQCRulePhrase, 0}:      {PQCRulePhrase, 1},
		{PQCRulePhrase, 31}:     {PQCRulePhrase, 32},
		{PQCRulePath, 31}:       {PQCRulePath, 32},
		{PQCRuleLegacy, 0}:      {PQCRulePhrase, 0},
		{PQCRuleRawSpelling, 0}: {PQCRulePhrase, 0},
		// A raw-spelling key rotates to the canonical rule 1 key of the same generation.
		{PQCRuleRawSpelling, 5}:  {PQCRulePhrase, 5},
		{PQCRuleRawSpelling, 32}: {PQCRulePhrase, 32},
	} {
		got, err := NextPQCKeyRotation(in)
		if err != nil || got != want {
			t.Fatalf("NextPQCKeyRotation(%+v) = %+v, %v; want %+v", in, got, err, want)
		}
	}
	next, err := DerivePQCNextRotation(spec.Address, spec.Phrase, PQCKeyRuleMatch{PQCRulePath, 1}, 0)
	if err != nil || next.Rule != PQCRulePath || next.Generation != 2 {
		t.Fatalf("%+v %v", next, err)
	}
	if !bytes.Equal(next.Keypair.PublicKey, mustKP(t)(DerivePQCPathRule(spec.Address, spec.Phrase, 0, 2)).PublicKey) {
		t.Fatal("next rotation keypair is not path generation 2")
	}
	if _, err := NextPQCKeyRotation(PQCKeyRuleMatch{PQCRulePhrase, 33}); err == nil || !strings.Contains(err.Error(), "generation") || errors.Is(err, ErrPQCGenerationExhausted) {
		t.Fatalf("generation 33: %v", err)
	}
	if _, err := NextPQCKeyRotation(PQCKeyRuleMatch{PQCRuleRawSpelling, 33}); err == nil {
		t.Fatal("raw-spelling 33 accepted")
	}
	raw := pqcCase(t, "raw-spelling-24-word")
	rot, err := DerivePQCNextRotation(raw.Address, raw.Phrase, PQCKeyRuleMatch{PQCRuleRawSpelling, 1}, 0)
	if err != nil || rot.Rule != PQCRulePhrase || rot.Generation != 1 ||
		!bytes.Equal(rot.Keypair.PublicKey, mustKP(t)(DerivePQCPhraseRule(raw.Address, spec.Phrase, 1)).PublicKey) {
		t.Fatalf("raw-spelling 1 rotation: %+v %v", rot, err)
	}
	if _, err := NextPQCKeyRotation(PQCKeyRuleMatch{Rule: "bogus"}); err == nil {
		t.Fatal("unknown rule accepted")
	}
}

func TestPQCGenerationExhausted(t *testing.T) {
	spec := pqcCase(t, "spec-24-word")
	for _, rule := range []PQCKeyRule{PQCRulePhrase, PQCRulePath} {
		_, err := DerivePQCNextRotation(spec.Address, spec.Phrase, PQCKeyRuleMatch{rule, 32}, 0)
		var ex *PQCGenerationExhaustedError
		if !errors.As(err, &ex) || !errors.Is(err, ErrPQCGenerationExhausted) {
			t.Fatalf("%s 32: %v", rule, err)
		}
		if ex.Kind() != "pqc_generation_exhausted" || ex.Rule != rule || ex.Generation != 32 {
			t.Fatalf("%+v kind %s", ex, ex.Kind())
		}
		msg := strings.ToLower(err.Error())
		if !strings.Contains(msg, "move the funds to a new account") {
			t.Fatalf("message %q", err.Error())
		}
		if strings.Contains(msg, "abandon") {
			t.Fatal("the message contains the phrase")
		}
		if _, err := NextPQCKeyRotation(PQCKeyRuleMatch{rule, 32}); !errors.Is(err, ErrPQCGenerationExhausted) {
			t.Fatalf("NextPQCKeyRotation %s 32: %v", rule, err)
		}
	}
}

func TestResolvePQCKeyRawSpelling(t *testing.T) {
	c := pqcCase(t, "raw-spelling-24-word")
	spec := pqcCase(t, "spec-24-word")
	var want string
	for _, k := range c.Keys {
		if k.Rule == PQCRuleRawSpelling && k.Generation == 0 {
			want = k.PublicKeySha256
		}
	}
	registered := mustKP(t)(DerivePQCRawSpelling(c.Address, c.Phrase)).PublicKey
	if pkSha(registered) != want {
		t.Fatal("raw-spelling key differs from the vector")
	}
	srv := restServing(t, registered, nil)
	got, err := ResolvePQCKey(context.Background(), c.Address, c.Phrase, ResolvePQCKeyOptions{REST: srv.URL})
	if err != nil || got.Rule != PQCRuleRawSpelling || got.Generation != 0 {
		t.Fatalf("%+v %v", got, err)
	}
	if !bytes.Equal(got.Keypair.PublicKey, registered) {
		t.Fatal("returned keypair is not the registered key")
	}
	// The canonical spelling cannot reach it: it is recognised from the typed phrase only.
	_, err = ResolvePQCKeyOffline(c.Address, spec.Phrase, registered, ResolvePQCKeyOfflineOptions{})
	var nf *PQCKeyNotFoundError
	if !errors.As(err, &nf) || nf.Reason != PQCKeyNoMatch {
		t.Fatalf("canonical spelling: %v", err)
	}
	if !strings.Contains(err.Error(), "raw-spelling") {
		t.Fatalf("no-match message does not mention the raw-spelling key: %q", err.Error())
	}
	// For a typed phrase, the phrase rule still matches first when it is the registered key.
	canonical := mustKP(t)(DerivePQCCanonical(c.Address, c.Phrase)).PublicKey
	got, err = ResolvePQCKeyOffline(c.Address, c.Phrase, canonical, ResolvePQCKeyOfflineOptions{})
	if err != nil || got.Rule != PQCRulePhrase || got.Generation != 0 {
		t.Fatalf("canonical key from the typed phrase: %+v %v", got, err)
	}
}

func TestResolvePQCKeyRawSpellingRotations(t *testing.T) {
	c := pqcCase(t, "raw-spelling-24-word")
	spec := pqcCase(t, "spec-24-word")
	for _, k := range c.Keys {
		if k.Rule != PQCRuleRawSpelling || k.Generation == 0 {
			continue
		}
		registered := mustKP(t)(DerivePQCKeyByRule(c.Address, c.Phrase, PQCKeyRuleMatch{PQCRuleRawSpelling, k.Generation}, 0)).PublicKey
		if pkSha(registered) != k.PublicKeySha256 {
			t.Fatalf("raw-spelling %d differs from the vector", k.Generation)
		}
		srv := restServing(t, registered, nil)
		got, err := ResolvePQCKey(context.Background(), c.Address, c.Phrase, ResolvePQCKeyOptions{REST: srv.URL})
		if err != nil || got.Rule != PQCRuleRawSpelling || got.Generation != k.Generation {
			t.Fatalf("raw-spelling %d: %+v %v", k.Generation, got, err)
		}
		// Recognised from the phrase as stored only, never from the canonical spelling.
		if _, err := ResolvePQCKeyOffline(c.Address, spec.Phrase, registered, ResolvePQCKeyOfflineOptions{}); !errors.Is(err, ErrPQCKeyNotFound) {
			t.Fatalf("canonical spelling found raw-spelling %d: %v", k.Generation, err)
		}
	}
	// The cache keeps a raw-spelling generation like any other.
	cache := NewPQCKeyRuleMemoryCache()
	gen2 := mustKP(t)(DerivePQCKeyByRule(c.Address, c.Phrase, PQCKeyRuleMatch{PQCRuleRawSpelling, 2}, 0)).PublicKey
	if _, err := ResolvePQCKeyOffline(c.Address, c.Phrase, gen2, ResolvePQCKeyOfflineOptions{Cache: cache}); err != nil {
		t.Fatal(err)
	}
	if m, ok := cache.Get(c.Address); !ok || m != (PQCKeyRuleMatch{PQCRuleRawSpelling, 2}) {
		t.Fatalf("cache %+v %v", m, ok)
	}
	if _, err := DerivePQCKeyByRule(c.Address, c.Phrase, PQCKeyRuleMatch{PQCRuleRawSpelling, 33}, 0); err == nil {
		t.Fatal("raw-spelling 33 accepted")
	}
}

func TestResolvePQCKeyLegacyNeedsValidPhrase(t *testing.T) {
	spec := pqcCase(t, "spec-24-word")
	junk := "not a valid phrase at all"
	legacy := mustKP(t)(DerivePQCLegacy(junk)).PublicKey
	_, err := ResolvePQCKeyOffline(spec.Address, junk, legacy, ResolvePQCKeyOfflineOptions{})
	if err == nil || !strings.Contains(err.Error(), "invalid mnemonic") {
		t.Fatalf("junk phrase: %v", err)
	}
	if _, err := DerivePQCKeyByRule(spec.Address, junk, PQCKeyRuleMatch{Rule: PQCRuleLegacy}, 0); err == nil {
		t.Fatal("legacy accepted a junk phrase")
	}
	if _, err := DerivePQCKeyByRule(spec.Address, junk, PQCKeyRuleMatch{Rule: PQCRuleRawSpelling}, 0); err == nil {
		t.Fatal("raw-spelling accepted a junk phrase")
	}
}
