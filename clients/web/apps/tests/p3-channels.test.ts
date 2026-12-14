import test from "node:test";
import assert from "node:assert/strict";
import { normalizeEgpInput, formatPiastres } from "../../../shared/src/money.js";
import { p3Translate, verifyCatalogParity } from "../src/p3i18n.js";
import {
  applyAuthoritativeLookup,
  canSubmitSecondPayment,
  createInitialInstructionState,
  markTransportUncertain
} from "../src/p3state.js";

test("P3 catalog has complete non-empty EN/AR parity and required sample copy", () => {
  const parity = verifyCatalogParity();
  assert.equal(parity.ok, true, JSON.stringify(parity));
  assert.equal(p3Translate("en", "environment.simulated"), "Simulation · No real funds");
  assert.equal(p3Translate("ar", "environment.simulated"), "محاكاة · لا تُستخدم أموال حقيقية");
  assert.equal(p3Translate("en", "account.available"), "Available balance");
  assert.equal(p3Translate("ar", "account.available"), "الرصيد المتاح");
  assert.equal(p3Translate("en", "payment.pending"), "Awaiting approval");
  assert.equal(p3Translate("ar", "payment.pending"), "بانتظار الموافقة");
  assert.equal(p3Translate("en", "payment.unknown"), "Checking transfer status");
  assert.equal(p3Translate("ar", "payment.unknown"), "جارٍ التحقق من حالة التحويل");
  assert.equal(
    p3Translate("en", "payment.selfApproval"),
    "Another authorized person must approve this payment."
  );
  assert.equal(
    p3Translate("ar", "payment.selfApproval"),
    "يجب أن يعتمد هذه الدفعة شخص آخر مخوّل بذلك."
  );
});

test("Arabic-Indic and Western EGP inputs normalize identically to exact integer piastres", () => {
  const en = normalizeEgpInput("1,234.50");
  const ar = normalizeEgpInput("١٬٢٣٤٫٥٠");
  assert.equal(en.ok, true);
  assert.equal(ar.ok, true);
  if (en.ok && ar.ok) {
    assert.equal(en.piastres, "123450");
    assert.equal(ar.piastres, "123450");
    assert.equal(formatPiastres(en.piastres, "en"), "1,234.50 EGP");
    assert.equal(formatPiastres(ar.piastres, "ar"), "١٬٢٣٤٫٥٠ ج.م");
  }
  assert.equal(normalizeEgpInput("1,234,50").ok, false);
  assert.equal(normalizeEgpInput("12.345").ok, false);
  assert.equal(normalizeEgpInput("١23").ok, false);
});

test("Offline transport drop preserves instruction identity and blocks second duplicate payment", () => {
  const initial = createInitialInstructionState("cli-01", "idem-01", "300000", "CONV", "2026-05-10");
  assert.equal(canSubmitSecondPayment(initial), true);
  const dropped = markTransportUncertain(initial, "OFFLINE_UNCERTAIN");
  assert.equal(dropped.status, "UNKNOWN");
  assert.equal(dropped.idempotencyKey, "idem-01");
  assert.equal(canSubmitSecondPayment(dropped), false);

  const recovered = applyAuthoritativeLookup(dropped, {
    found: true,
    status: "SETTLED",
    instructionId: "INST-01",
    postingReference: "POST-01"
  });
  assert.equal(recovered.status, "SETTLED");
  assert.equal(recovered.postingReference, "POST-01");
  assert.equal(recovered.idempotencyKey, "idem-01");
  assert.equal(canSubmitSecondPayment(recovered), false);
});
