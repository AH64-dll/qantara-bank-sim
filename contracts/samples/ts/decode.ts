import { verifyClose, type CloseContext } from "./snapshot.js";
import type { CloseSnapshot } from "../../generated/ts/index.js";
import { readFileSync, writeFileSync } from "node:fs";
import { Ajv2020 } from "ajv/dist/2020.js";
import formats from "ajv-formats";
import type { IdentityScope, ApiError, PayrollRequest, PayrollResponse, PaymentPosted } from "../../generated/ts/index.js";

function read(path: string) {
  return JSON.parse(readFileSync(path, "utf8"));
}

const ajv = new Ajv2020();
formats.default(ajv);
const { components } = read("contracts/openapi.json");
function validator<T>(name: string) {
  return ajv.compile<T>({ $defs: JSON.parse(JSON.stringify(components.schemas)
    .replaceAll("#/components/schemas/", "#/$defs/")), $ref: "#/$defs/" + name });
}
const payroll = validator<PayrollRequest>("PayrollRequest");
const event = validator<PaymentPosted>("PaymentPosted");
const response = validator<PayrollResponse>("PayrollResponse");

const scope = validator<IdentityScope>("IdentityScope");
const error = validator<ApiError>("ApiError");
type Vector = { kind: "identity-scope" | "error" | "payroll" | "event" | "response"; data: unknown };
function decode({ kind, data }: Vector) {
  switch (kind) {
    case "payroll": {
      if (!payroll(data)) return null;
      const ids = new Set(data.items.map(item => item.itemId));
      const total = data.items.reduce((sum, item) => sum + BigInt(item.amount.piastres), 0n);
      return ids.size === data.items.length && total <= 9223372036854775807n ? data : null;
    }
    case "identity-scope": return scope(data) ? data : null;
    case "error": return error(data) ? data : null;
    case "event": return event(data) ? data : null;
    case "response": return response(data) ? data : null;
  }
}
const vectors: Vector[] = read("build/vectors.json");
writeFileSync("build/ts.json", JSON.stringify(vectors.map(decode)));

const close = validator<CloseSnapshot>("CloseSnapshot");
const key = await crypto.subtle.importKey("spki", readFileSync("build/close-public.der"),
  "Ed25519", false, ["verify"]);
const cases: {data: unknown; context: CloseContext}[] = read("build/close-vectors.json");
const decisions = await Promise.all(cases.map(({data, context}) =>
  close(data) && verifyClose(data, context, key)));
writeFileSync("build/close-ts.json", JSON.stringify(decisions));
