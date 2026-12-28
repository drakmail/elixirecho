// A separate test oracle. No runtime resources or generated code for Echo.app.
import * as m from "ts-mls";
import { CIPHERSUITE, PQ_CIPHERSUITE } from "../../web/app/src/proto.js";
const dir = Deno.args[0] + "/";
const put = (file, data) => Deno.writeFileSync(dir + file, data);
const get = (file) => Deno.readFileSync(dir + file);
const encode = (msg) => m.encode(m.mlsMessageEncoder, msg);
const decode = (file) => m.decode(m.mlsMessageDecoder, get(file));
const suite = await m.getCiphersuiteImpl(
  Deno.args[1] === "pq" ? PQ_CIPHERSUITE : CIPHERSUITE,
);
const context = {
  cipherSuite: suite,
  authService: m.unsafeTestingAuthenticationService,
};
const credential = {
  credentialType: 1,
  identity: new TextEncoder().encode('{"n":"Web"}'),
};
if (Deno.args[2] === "start") {
  const pair = await m.generateKeyPackage({ credential, cipherSuite: suite });
  put(
    "web",
    encode({
      version: m.protocolVersions.mls10,
      wireformat: m.wireformats.mls_key_package,
      keyPackage: pair.publicPackage,
    }),
  );
  put("private", m.encode(m.privateKeyPackageEncoder, pair.privatePackage));
} else {
  const keyPackage = decode("web").keyPackage;
  const privateKeys = m.decode(m.privateKeyPackageDecoder, get("private"));
  let state = await m.joinGroup({
    context,
    welcome: decode("welcome").welcome,
    keyPackage,
    privateKeys,
  });
  for (const file of ["message", "add", "rotate", "remove", "last"]) {
    const r = await m.processMessage({
      context,
      state,
      message: decode(file),
      callback: () => "accept",
    });
    state = r.newState;
    if (file === "message" || file === "last") {
      if (new TextDecoder().decode(r.message) !== file) {
        throw Error("Invalid application data");
      }
    }
  }
  const result = await m.createApplicationMessage({
    context,
    state,
    message: new TextEncoder().encode("back"),
  });
  put("back", encode(result.message));
}
