import assert from "node:assert/strict";
import {createHash} from "node:crypto";
import {readFileSync} from "node:fs";
import {Ajv2020} from "ajv/dist/2020.js";
import addFormats from "ajv-formats";

const read = p => JSON.parse(readFileSync(p, "utf8"));
const spec = read("contracts/openapi.json");
const plan = read(process.argv[2]);
const stream = readFileSync(process.argv[3], "utf8");
const commands = stream.trimEnd().split("\n").map(line => JSON.parse(line));
const digest = data => createHash("sha256").update(data).digest("hex");
assert.equal(plan.apiVersion, spec.info.version);
assert.equal(plan.openingSha256, digest(readFileSync("contracts/examples/opening.json")));
assert.equal(plan.streamDigest, digest(stream));
assert.equal(plan.streamDigest, "3097c8cd50d965d7239fe418346d7fcda3922a7e6c0d9930668573fd627af064");
const expected = [
  ["fundTill", 201, "branch-cash-B"], ["depositCash", 201, "branch-cash-A"],
  ["submitPayroll", 201, undefined], ["approvePayroll", 403, commands[2].clientInstructionId],
  ["approvePayroll", 200, commands[2].clientInstructionId], ["withdrawCash", 201, "branch-cash-B"],
  ["closePeriod", 202, "2026-03-01"],
];
const ajv = addFormats(new Ajv2020());
const defs = JSON.parse(JSON.stringify(spec.components.schemas).replaceAll("#/components/schemas/", "#/$defs/"));
assert.equal(commands.length, expected.length);
assert.equal(plan.requests.length, expected.length);
assert.equal(new Set(plan.requests.map(r => r.idempotencyKey)).size, expected.length);
for (const [i, [name, status, target]] of expected.entries()) {
  const cmd = commands[i], request = plan.requests[i];
  for (const field of ["step","eventId","businessInstant","idempotencyKey"]) assert.equal(request[field], cmd[field]);
  assert.equal(plan.runId, cmd.runId);
  assert.equal(request.actorId, i === 0 ? commands[5].actorId : cmd.actorId);
  assert.equal(request.targetRef, target);
  assert.equal(request.expectedHttpStatus, status);
  const [method, path] = request.endpoint.split(" ");
  assert.equal(method, "POST");
  const op = spec.paths[path].post;
  assert.equal(op.operationId, name);
  assert.ok(op.responses[status] ?? (status === 403 && op.responses.default));
  const key = op.parameters.find(p => p.name === "Idempotency-Key");
  assert.ok(key.required && ajv.validate(key.schema, request.idempotencyKey));
  const ref = op.requestBody.content["application/json"].schema.$ref;
  const validate = ajv.compile({$defs:defs, $ref:ref.replace("#/components/schemas/", "#/$defs/")});
  assert.ok(validate(request.body), name + " " + ajv.errorsText(validate.errors));
  if (i >= 2 && i <= 4) assert.deepEqual(request.body, cmd.payload);
  if (i === 1 || i === 5) {
    assert.equal(request.body.clientInstructionId, cmd.clientInstructionId);
    assert.deepEqual(request.body.amount, cmd.payload.amount);
    assert.equal(request.body.accountReference, i === 1 ? cmd.payload.creditAccountId : cmd.payload.debitAccountId);
  }
}
assert.equal(plan.requests[0].body.allocationKey, commands[0].effectId);
assert.equal(plan.requests[0].body.amount.piastres, commands[0].amountPiastres);
console.log("All seven requests match the F4 stream and v1.1 operations, headers and bodies");
