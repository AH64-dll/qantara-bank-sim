import assert from "node:assert/strict";
import { createHash, generateKeyPairSync, sign, verify } from "node:crypto";
import { readFileSync, writeFileSync } from "node:fs";
import { Ajv2020 } from "ajv/dist/2020.js";
import addFormats from "ajv-formats";

const read = path => JSON.parse(readFileSync(path, "utf8"));
const spec = read("contracts/openapi.json");
const fixture = read("acceptance/fixtures/payroll.json");
const original = structuredClone(spec);
original.info.version = "1.0.0";
const operations = [
  ["tills", "openTill", "TillRegistration", "TillStatus", 201],
  ["tills/{id}", "readTill", null, "TillStatus", 200],
  ["tills/{id}/funding", "fundTill", "TillFunding", "TillReceipt", 201],
  ["tills/{id}/deposits", "depositCash", "TillMovement", "TillReceipt", 201],
  ["tills/{id}/withdrawals", "withdrawCash", "TillMovement", "TillReceipt", 201],
  ["tills/{id}/counts", "countTill", "TillCount", "TillReconciliation", 201],
  ["cash-counts/{id}/reviews", "reviewCount", "TillReview", "TillReconciliation", 200],
  ["periods/{id}/close", "closePeriod", "CloseRequest", "CloseStatus", 202],
  ["periods/{id}", "getPeriod", null, "CloseStatus", 200],
  ["periods/{id}/snapshot", "getCloseSnapshot", null, "CloseSnapshot", 200],
];
const extra = new Set(["BookTotals", "CashBalance", "CountVariance"]);
const schemaName = body => body.content["application/json"].schema.$ref.split("/").at(-1);
for (const [suffix, name, input, output, status] of operations) {
  const path = "/v1/" + suffix;
  const op = spec.paths[path][input ? "post" : "get"];
  assert.equal(op.operationId, name);
  assert.equal(op.security, undefined); // Inherit v1 bearer requirement.
  assert.equal(op.parameters.filter(p => p.in === "path" && p.name === "id" && p.required).length,
               Number(path.includes("{id}")));
  if (input) {
    assert.equal(op.requestBody.required, true);
    assert.equal(schemaName(op.requestBody), input);
    extra.add(input);
  }
  assert.equal(schemaName(op.responses[status]), output);
  assert.equal(schemaName(op.responses.default), "ApiError");
  extra.add(output);
  delete original.paths[path];
}
for (const name of extra) delete original.components.schemas[name];
// SHA-256 of JSON.stringify(parsed 1.0.0) from the independently reviewed bundle.
assert.equal(createHash("sha256").update(JSON.stringify(original)).digest("hex"),
  "d8f0d8abf2f58f32e5cbc102a879cdb1d7ad7d350cba75a664a457c121049474");

const ajv = addFormats(new Ajv2020());
const defs = JSON.parse(JSON.stringify(spec.components.schemas).replaceAll("#/components/schemas/", "#/$defs/"));
const money = {currency:"EGP", piastres:"50000"};
const businessDate = "2026-03-01";
const {countedCashBPiastres, bookCashBPiastres, shortagePiastres} = fixture.cashCountShortageAtBranchB;
const count = {businessDate, attempt:1, countedPiastres:countedCashBPiastres};
const totals = {book:"CONV", currency:"EGP", grossDebitsPiastres:fixture.closing.grossDebits,
  grossCreditsPiastres:fixture.closing.grossCredits};
const unsigned = {simulationId:"run-7", periodId:"p1", businessDate, revision:1,
  cutoff:"2026-03-01T17:00:00Z", policy:"ORG-1", sourceDigest:"a".repeat(64),
  totals:[totals], signerId:"reviewer", keyId:"synthetic-1"};
const {privateKey, publicKey} = generateKeyPairSync("ed25519");
const canonical = value => Array.isArray(value) ? value.map(canonical) :
  value && typeof value === "object" ? Object.fromEntries(Object.keys(value).sort().map(k => [k,canonical(value[k])])) : value;
const bytes = value => Buffer.from(JSON.stringify(canonical(value)));
const signature = sign(null, bytes(unsigned), privateKey);
assert(verify(null, bytes(unsigned), publicKey, signature));
for (const change of [{simulationId:"run-8"},{revision:2},{totals:[{...totals,grossCreditsPiastres:"1"}]}])
  assert(!verify(null, bytes({...unsigned,...change}), publicKey, signature));
const samples = {
  CashBalance:"0", CountVariance:"-"+shortagePiastres,
  TillRegistration:{branchId:"A",code:"A-1",book:"CONV",custodianActorId:"teller"},
  TillStatus:{cashUnitId:"B",branchId:"B",code:"B-1",book:"ISL",state:"OPEN",balancePiastres:"0"},
  TillFunding:{clientInstructionId:"open-1",allocationKey:"capital-1",amount:{...money,piastres:"500000"}},
  TillMovement:{clientInstructionId:"w-1",accountReference:"employee-b",amount:money},
  TillReceipt:{instructionId:"w",revision:1,journalId:"j4",cashUnitId:"B",cashUnitBalancePiastres:bookCashBPiastres},
  TillCount:count, TillReview:{note:"تمت مراجعة فرق النقدية"},
  TillReconciliation:{...count,cashCountId:"c",cashUnitId:"B",expectedPiastres:bookCashBPiastres,
    variancePiastres:"-"+shortagePiastres,status:"VARIANCE_OPEN"},
  CloseRequest:{clientInstructionId:"close-1",businessDate},
  CloseStatus:{periodId:"p1",businessDate,state:"CLOSING",unresolvedCounts:1},
  BookTotals:totals, CloseSnapshot:{...unsigned,signature:signature.toString("base64url")}
};
assert.deepEqual(new Set(Object.keys(samples)),extra);
let rejected = 0;
for (const [name, sample] of Object.entries(samples)) {
  const validate = ajv.compile({$defs:defs,$ref:"#/$defs/"+name});
  const reject = value => { assert(!validate(value),name+" accepted "+JSON.stringify(value)); rejected++; };
  assert(validate(sample),name);
  if (typeof sample === "object") {
    reject({...sample, actorId:"injected"});
    for (const key of Object.keys(sample)) {
      const partial = {...sample};
      delete partial[key];
      reject(partial);
    }
  } else {
    for (const bad of ["-0","01","1.5",1,"9223372036854775808","١"]) reject(bad);
  }
  if (name === "TillCount") {
    for (const countedPiastres of ["-1","00","1e5",100]) reject({...count,countedPiastres});
    reject({...count,businessDate:"2026-02-29"});
    reject({...count,attempt:0});
  }
  if (name === "TillMovement") reject({...sample,amount:{...money,piastres:"0"}});
  if (name === "TillReview") reject({note:"  "});
  if (name === "CloseSnapshot") {
    reject({...sample,totals:[]});
    reject({...sample,signature:"short"});
    reject({...sample,cutoff:"2026-03-01T19:00:00+02:00"});
  }
}
console.log(`Bank day v1.1 passed: unchanged v1.0, 10 operations, ${extra.size} examples, ${rejected} invalid inputs, signature tamper checks`);
// The private key remains in this process. Other runtimes receive the public proof only.
writeFileSync("build/signed-close.json", JSON.stringify(samples.CloseSnapshot));
writeFileSync("build/close-public.der", publicKey.export({format:"der",type:"spki"}));
