import assert from "node:assert/strict";
import test from "node:test";
import { formatPiastresEgp, tOversight, verifyCatalogParity } from "../src/i18n.js";

test("oversight catalog has 100% EN/AR parity and EG01 banner copy", () => {
  const parity = verifyCatalogParity();
  assert.equal(parity.ok, true, `Parity errors: ar=${parity.missingInAr.join(",")} en=${parity.missingInEn.join(",")}`);
  assert.equal(tOversight("en", "environment.simulated"), "Simulation · No real funds");
  assert.equal(tOversight("ar", "environment.simulated"), "محاكاة · لا تُستخدم أموال حقيقية");
});

test("piastres formatter formats negative and billion-scale synthetic balances accurately", () => {
  assert.equal(formatPiastresEgp("500000000000", "en"), "5,000,000,000.00 EGP");
  assert.equal(formatPiastresEgp("-10000000000", "ar"), "-١٠٠٬٠٠٠٬٠٠٠٫٠٠ ج.م");
});
