import type { BookTotals, CloseSnapshot } from "../../generated/ts/index.js";

type Header = Omit<CloseSnapshot, "signature" | "totals">;
export type CloseContext = { header: Header; books: BookTotals["book"][] };

function canonical(value: unknown): string {
  return JSON.stringify(value, (_, item) =>
    item !== null && typeof item === "object" && !Array.isArray(item)
      ? Object.fromEntries(Object.keys(item).sort().map(k => [k, item[k]]))
      : item);
}

// The caller validates the schema and resolves the expected header, ordered
// active books, and signer key independently from the candidate document.
export async function verifyClose(snapshot: CloseSnapshot, trusted: CloseContext, key: CryptoKey) {
  const { signature, ...body } = snapshot;
  const { totals, ...header } = body;
  if (canonical(header) !== canonical(trusted.header) ||
      totals.length === 0 || totals.length !== trusted.books.length ||
      !totals.every((row, i) => row.book === trusted.books[i] &&
        row.currency === "EGP" && row.grossDebitsPiastres === row.grossCreditsPiastres)) return false;
  // A canonical unpadded Ed25519 signature ends with four zero pad bits.
  if (!/^[A-Za-z0-9_-]{85}[AQgw]$/.test(signature)) return false;
  const binary = atob(signature.replaceAll("-", "+").replaceAll("_", "/") + "==");
  return crypto.subtle.verify("Ed25519", key, Uint8Array.from(binary, c => c.charCodeAt(0)),
    new TextEncoder().encode(canonical(body)));
}
