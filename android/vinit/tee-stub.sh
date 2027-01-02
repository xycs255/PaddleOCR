#!/bin/bash
# vmkeys.so、vmgk 连的时候用的空库：里面只有名字。用法：tee-stub.sh 编译器 放哪。名字在真的库里有没有，tee-test.sh 对着底座查
set -euo pipefail
CC="$1"; D="$2"; mkdir -p "$D"
lib() { local so="$1"; shift; printf '.globl %s\n' "$@" | sed 's/^.globl \(.*\)$/.globl \1\n.type \1, %function\n\1:/' | "$CC" -shared -nostdlib -x assembler -Wl,-soname,"$so" -o "$D/$so" -; }
lib libcrypto.so EVP_aes_256_gcm EVP_CIPHER_CTX_new EVP_CIPHER_CTX_free EVP_CIPHER_CTX_ctrl EVP_EncryptInit_ex EVP_EncryptUpdate EVP_EncryptFinal_ex \
  EVP_DecryptInit_ex EVP_DecryptUpdate EVP_DecryptFinal_ex RAND_bytes EVP_PBE_scrypt HMAC EVP_sha256
B=RKNS_14TKeymasterBlobI20keymaster_key_blob_tEE
lib libkeymaster_portable.so "_ZN9keymaster29SerializeIntegrityAssuredBlobE${B}RKNS_16AuthorizationSetES7_S7_PS2_" \
  "_ZN9keymaster31DeserializeIntegrityAssuredBlobE${B}RKNS_16AuthorizationSetEPS2_PS5_S9_" \
  _ZN9keymaster22FullUpgradeSoftKeyBlobERKNSt3__110unique_ptrINS_3KeyENS0_14default_deleteIS2_EEEEjjNS0_8optionalIjEES9_RKNS_16AuthorizationSetEPNS_14TKeymasterBlobI20keymaster_key_blob_tEE
lib libc++.so _Znam _ZdaPv
