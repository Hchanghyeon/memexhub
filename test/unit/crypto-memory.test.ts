import { execFileSync } from "node:child_process";
import { describe, expect, it } from "vitest";
import { b64url, fromB64url } from "../../src/core/crypto.js";

describe("b64url on large input", () => {
  it("round-trips across chunk edges", () => {
    for (const n of [0, 1, 2, 3, 0x7fff, 0x8000, 0x8001, 0x10001]) {
      const b = Uint8Array.from({ length: n }, (_, i) => (i * 31 + 7) & 255);
      expect(b64url(b)).toBe(Buffer.from(b).toString("base64url"));
      expect(Buffer.from(fromB64url(b64url(b))).equals(Buffer.from(b))).toBe(true);
    }
  });

  it("encodes 20 MB in a small heap (a backup must not run the server out of memory)", () => {
    const code = `import { b64url } from "./src/core/crypto.ts"; console.log(b64url(new Uint8Array(20e6).fill(200)).length)`;
    const out = execFileSync(process.execPath, ["--max-old-space-size=128", "--import", "tsx", "--input-type=module", "-e", code], { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] });
    expect(Number(out)).toBe(Math.ceil((20e6 * 4) / 3));
  }, 60_000);
});
