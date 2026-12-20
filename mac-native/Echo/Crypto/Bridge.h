#ifndef ECHO_BRIDGE_H
#define ECHO_BRIDGE_H
#include <stddef.h>
#include <stdint.h>
#include "../../Vendor/dsa/api.h"
#include "../../Vendor/kem/api.h"
#include "../../Vendor/common/fips202.h"
int PQCLEAN_MLKEM768_CLEAN_crypto_kem_keypair_derand(uint8_t *, uint8_t *, const uint8_t *);
int echo_sign(const uint8_t *secret, const uint8_t *hash, uint8_t *pub, uint8_t *sig);
int echo_verify(const uint8_t *pub, const uint8_t *hash, const uint8_t *sig);
#endif
