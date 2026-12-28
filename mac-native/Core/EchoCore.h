// The shared core of the Echo clients for Swift, see shared-native/core. No C++ exception
// gets out: a call that returns false or null has failed and leaves nothing to free.
#ifndef ECHO_CORE_H
#define ECHO_CORE_H
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif
#pragma clang assume_nonnull begin

// Memory of the caller, used only during the call.
typedef struct {
    const uint8_t *_Nullable data;
    size_t size;
} EchoView;

// Memory for the caller, who returns it with echo_free().
typedef struct {
    uint8_t *_Nullable data;
    size_t size;
} EchoBytes;

// Wipes the memory as well.
void echo_free(void *_Nullable data, size_t size);

// A key package and its private keys. The suite is 0xf013 or 0xf017.
typedef struct {
    EchoBytes package;
    EchoBytes secrets;
    EchoBytes key; // the public signing key
} EchoIdentity;

bool echo_identity_new(uint16_t suite, EchoView credential, EchoIdentity *identity);
bool echo_identity_load(uint16_t suite, EchoView package, EchoView secrets, EchoIdentity *identity);
bool echo_identity_sign(uint16_t suite, EchoView package, EchoView secrets, EchoView message,
                        EchoBytes *signature);
bool echo_inspect(uint16_t suite, EchoView package, EchoBytes *key, EchoBytes *credential);
bool echo_verify(uint16_t suite, EchoView key, EchoView message, EchoView signature);

// A group never changes, so all threads may use it. A call that moves the group forward
// returns a new one. Each is freed with echo_group_free().
typedef struct EchoGroup EchoGroup;

EchoGroup *_Nullable echo_group_new(uint16_t suite, EchoView package, EchoView secrets);
EchoGroup *_Nullable echo_group_join(uint16_t suite, EchoView package, EchoView secrets, EchoView welcome);
EchoGroup *_Nullable echo_group_restore(EchoView snapshot);
void echo_group_free(EchoGroup *group);

uint16_t echo_group_suite(const EchoGroup *group);
uint64_t echo_group_epoch(const EchoGroup *group);
uint32_t echo_group_index(const EchoGroup *group);
bool echo_group_id(const EchoGroup *group, EchoBytes *id);
bool echo_group_members(const EchoGroup *group, void *context,
                        void (*visit)(void *context, uint32_t index, EchoView key, EchoView credential));
bool echo_group_snapshot(const EchoGroup *group, EchoBytes *snapshot);
// Reads late messages after the group has moved on.
bool echo_group_reader(const EchoGroup *group, EchoBytes *reader);
bool echo_group_sign(const EchoGroup *group, EchoView message, EchoBytes *signature);
bool echo_group_export(const EchoGroup *group, EchoView label, EchoBytes *secret);
bool echo_group_open(const EchoGroup *group, uint32_t sender, EchoView label, EchoView key,
                     EchoView ciphertext, EchoBytes *plaintext);
// New keys for this member, and keys for another device of the same person.
bool echo_group_renew(const EchoGroup *group, EchoIdentity *identity);
bool echo_group_device(const EchoGroup *group, EchoView name, EchoIdentity *identity);

// Without a package nobody is added and there is no welcome.
EchoGroup *_Nullable echo_group_commit(const EchoGroup *group, EchoView package, const uint32_t *_Nullable remove,
                                       size_t removed, EchoBytes *commit, EchoBytes *welcome);
EchoGroup *_Nullable echo_group_protect(const EchoGroup *group, EchoView plaintext, EchoBytes *message);

typedef enum { EchoMessage, EchoCommit, EchoRemoved, EchoObsolete } EchoKind;

typedef struct {
    EchoKind kind;
    uint32_t sender;
    EchoBytes plaintext;
    EchoBytes authenticated; // the open data of a commit
    EchoBytes reader;        // a commit: for the epoch that has ended, a late message: replaces the reader
    bool readmitted;         // the commit that removes this device also adds it again
    EchoGroup *_Nullable group; // null if the group stays as it is
} EchoReceived;

bool echo_group_message_epoch(const EchoGroup *group, EchoView message, uint64_t *epoch);
bool echo_group_receive(const EchoGroup *group, EchoView message, uint32_t admin, EchoReceived *received);
bool echo_group_receive_late(const EchoGroup *group, EchoView reader, EchoView message, EchoReceived *received);

// The keys of missing messages, as opaque numbers.
bool echo_group_kept_keys(const EchoGroup *group, void *context, void (*visit)(void *context, uint64_t key));
EchoGroup *_Nullable echo_group_forget(const EchoGroup *group, const uint64_t *_Nullable keys, size_t count);

// Events are JSON objects as in the Nostr protocol. Signing adds id, pubkey and sig.
bool echo_nostr_sign(EchoView event, EchoBytes *result);
bool echo_nostr_verify(EchoView event);

#pragma clang assume_nonnull end
#ifdef __cplusplus
}
#endif
#endif
