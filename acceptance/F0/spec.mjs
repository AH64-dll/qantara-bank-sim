import SwaggerParser from "@apidevtools/swagger-parser";
import protobuf from "protobufjs";
import assert from "node:assert/strict";

const spec = await SwaggerParser.validate("contracts/openapi.json", {resolve: {external: false}});
assert.equal(spec.info.version, "1.0.0");
for (const path of Object.values(spec.paths)) {
  if (path.post) assert(path.post.parameters.some(p =>
    p.in === "header" && p.name === "Idempotency-Key" && p.required));
}
const proto = await protobuf.load("contracts/worker.proto");
const service = proto.lookupService("bank.worker.v1.WorkerControl");
assert.deepEqual(Object.keys(service.methods), ["StartRun", "PauseRun", "ResumeRun", "GetRunStatus"]);
const command = proto.lookupType("bank.worker.v1.RunCommand");
const example = {runId: "run-7", commandId: "pause-01", expectedRunVersion: 2};
assert.deepEqual(command.toObject(command.decode(command.encode(example).finish()), {longs: Number}), example);
console.log("Validated OpenAPI and worker command round trip");
const status = proto.lookupType("bank.worker.v1.RunStatus");
for (const state of Object.values(status.lookupEnum("State").values)) {
  const message = {runId: "run-7", version: 4, state, committedOrdinal: 3, checkpointRef: "cp-1"};
  assert.deepEqual(status.toObject(status.decode(status.encode(message).finish()), {longs: Number}), message);
}
