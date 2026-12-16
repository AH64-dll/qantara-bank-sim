import assert from "node:assert/strict";
import test from "node:test";
import { SCALE_PROFILES, estimateBytes, tController, verifyCatalogParity } from "../src/i18n.js";

test("controller catalog has 100% EN/AR parity and EG01 banner copy", () => {
  const parity = verifyCatalogParity();
  assert.equal(parity.ok, true, `Parity errors: ar=${parity.missingInAr.join(",")} en=${parity.missingInEn.join(",")}`);
  assert.equal(tController("en", "environment.simulated"), "Simulation · No real funds");
  assert.equal(tController("ar", "environment.simulated"), "محاكاة · لا تُستخدم أموال حقيقية");
});

test("Egypt-Large scale profile matches national target bounds", () => {
  const large = SCALE_PROFILES["Egypt-Large"];
  assert.equal(large.branches, 500);
  assert.equal(large.customers, 10_000_000);
  assert.equal(large.employees, 20_000);
  assert.ok(estimateBytes(large.branches, large.customers) > 20_000_000_000);
});
