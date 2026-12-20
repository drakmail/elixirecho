#include "Bridge.h"
#include "../../Vendor/secp/include/secp256k1_schnorrsig.h"
#include <stdlib.h>
#include <string.h>

int PQCLEAN_randombytes(uint8_t *output, size_t n) {
    arc4random_buf(output, n);
    return 0;
}

int echo_sign(const uint8_t *secret, const uint8_t *hash, uint8_t *pub, uint8_t *sig) {
    secp256k1_context *ctx = secp256k1_context_create(SECP256K1_CONTEXT_NONE);
    secp256k1_keypair kp;
    secp256k1_xonly_pubkey pk;
    uint8_t randomness[64];
    arc4random_buf(randomness, sizeof(randomness));
    int ok = secp256k1_context_randomize(ctx, randomness)
        && secp256k1_keypair_create(ctx, &kp, secret)
        && secp256k1_keypair_xonly_pub(ctx, &pk, NULL, &kp)
        && secp256k1_xonly_pubkey_serialize(ctx, pub, &pk)
        && (!hash || secp256k1_schnorrsig_sign32(ctx, sig, hash, &kp, randomness + 32));
    memset_s(&kp, sizeof(kp), 0, sizeof(kp));
    secp256k1_context_destroy(ctx);
    return ok;
}

int echo_verify(const uint8_t *pub, const uint8_t *hash, const uint8_t *sig) {
    secp256k1_xonly_pubkey pk;
    const secp256k1_context *ctx = secp256k1_context_static;
    return secp256k1_xonly_pubkey_parse(ctx, &pk, pub)
        && secp256k1_schnorrsig_verify(ctx, sig, hash, 32, &pk);
}
