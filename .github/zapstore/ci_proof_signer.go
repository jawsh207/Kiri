// Added to zsp (cmd/zsp) by the Zapstore publish workflow, at build time only.
//
// zsp makes an app's Zapstore claim (its NIP-C1 proof) with the app's signing key, either in its
// interactive wizard or through a hotbox signer. Neither can run in GitHub Actions, so this gives
// "zsp publish" a third source: the release keystore that the workflow decodes from the
// repository's secrets. zsp then creates the claim during the publish, signs it and the release
// with SIGN_WITH, and checks the claim against the APK, exactly as with hotbox.
//
// Environment:
//   ZSP_CI_KEYSTORE   path to the release keystore (JKS or PKCS#12); unset turns this off
//   ZSP_CI_KEY_ALIAS  the key's alias in the keystore
//   ZSP_CI_PUBKEY     the Nostr public key to name in the claim (npub or hex), which must be
//                     the key that SIGN_WITH signs with
//   ZSP_CI_SELFTEST   when set, sign and check a claim, print the certificate, and stop: a
//                     dry run that sends nothing
//   KEYSTORE_PASSWORD, KEYSTORE_KEY_PASSWORD  read by zsp's own keystore loader

package main

import (
	"context"
	"crypto"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"os"
	"strings"
	"time"

	"github.com/nbd-wtf/go-nostr/nip19"
	"github.com/zapstore/zsp/v2"
	"github.com/zapstore/zsp/v2/internal/identity"
)

type ciProofSigner struct {
	key    crypto.PrivateKey
	cert   *x509.Certificate
	pubkey string
}

// SignProof signs zsp's claim message for pubkey with the release key.
func (s ciProofSigner) SignProof(_ context.Context, createdAt, expiry int64) (zsp.ProofSignature, error) {
	signature, err := identity.SignProofMessage(s.key, s.pubkey, createdAt, expiry)
	if err != nil {
		return zsp.ProofSignature{}, err
	}
	return zsp.ProofSignature{PublicKey: s.pubkey, CertificateHash: identity.ComputeCertHash(s.cert), Signature: signature}, nil
}

// ciKeystoreProofSigner returns the keystore signer, or nil when ZSP_CI_KEYSTORE is unset. A
// keystore or key that can't be used stops zsp here, before anything is sent.
func ciKeystoreProofSigner() zsp.ProofSigner {
	path := os.Getenv("ZSP_CI_KEYSTORE")
	if path == "" {
		return nil
	}
	pubkey, err := ciPubkeyHex(os.Getenv("ZSP_CI_PUBKEY"))
	if err != nil {
		fmt.Fprintln(os.Stderr, "ZSP_CI_PUBKEY:", err)
		os.Exit(1)
	}
	key, cert, err := loadIdentityMaterial(proofOptions{
		Keystore:       path,
		KeyAlias:       os.Getenv("ZSP_CI_KEY_ALIAS"),
		NonInteractive: true,
	})
	if err != nil {
		fmt.Fprintln(os.Stderr, "release keystore:", err)
		os.Exit(1)
	}
	signer := ciProofSigner{key: key, cert: cert, pubkey: pubkey}
	if os.Getenv("ZSP_CI_SELFTEST") != "" {
		ciSelfTest(signer)
	}
	return signer
}

// ciSelfTest signs a claim, checks it the way the catalog relay does, prints the certificate's
// SHA-256 and stops. zsp has already read zapstore.yaml and fetched the APK by now.
func ciSelfTest(signer ciProofSigner) {
	now := time.Now().Unix()
	signed, err := signer.SignProof(context.Background(), now, now+identity.DefaultExpiryUnix)
	if err != nil {
		fmt.Fprintln(os.Stderr, "self-test: sign:", err)
		os.Exit(1)
	}
	proof := &identity.IdentityProof{
		CertHash:  signed.CertificateHash,
		Signature: base64.StdEncoding.EncodeToString(signed.Signature),
		CreatedAt: now,
		Expiry:    now + identity.DefaultExpiryUnix,
	}
	result := identity.VerifyIdentityProofWithCert(proof, nil, signed.PublicKey, signer.cert)
	if !result.Valid || !result.CertHashMatch {
		fmt.Fprintln(os.Stderr, "self-test: the claim does not verify against the certificate:", result.Error)
		os.Exit(1)
	}
	fmt.Printf("self-test: OK. zapstore.yaml read, release APK fetched, claim signed and verified.\n")
	fmt.Printf("self-test: release certificate SHA-256 %s\n", signed.CertificateHash)
	os.Exit(0)
}

// ciPubkeyHex reads an npub or a 64-character hex public key.
func ciPubkeyHex(value string) (string, error) {
	value = strings.TrimSpace(value)
	if strings.HasPrefix(value, "npub1") {
		prefix, data, err := nip19.Decode(value)
		if err != nil || prefix != "npub" {
			return "", fmt.Errorf("not a valid npub")
		}
		return data.(string), nil
	}
	value = strings.ToLower(value)
	if decoded, err := hex.DecodeString(value); err == nil && len(decoded) == 32 {
		return value, nil
	}
	return "", fmt.Errorf("give an npub1… or a 64-character hex public key")
}
