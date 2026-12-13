import assert from "node:assert/strict";
import test from "node:test";
import fixtures from "../../../design/fixtures/f5-fixtures.json" with { type: "json" };
import { formatPiastres, normalizeEgpInput, sumPiastres } from "../src/money.js";

test("normalizes both sample amounts 1,234.50 and ١٬٢٣٤٫٥٠ to exact 123450 piastres", () => {
  const western = normalizeEgpInput("1,234.50");
  const arabic = normalizeEgpInput("١٬٢٣٤٫٥٠");

  assert.equal(western.ok, true);
  assert.equal(arabic.ok, true);
  if (western.ok && arabic.ok) {
    assert.equal(western.piastres, "123450");
    assert.equal(arabic.piastres, "123450");
    assert.equal(western.piastresBigInt, 123450n);
    assert.equal(arabic.piastresBigInt, 123450n);
    assert.deepEqual(western.money, { currency: "EGP", piastres: "123450" });
    assert.deepEqual(arabic.money, { currency: "EGP", piastres: "123450" });
  }
});

test("normalizes all valid fixtures accurately without float rounding", () => {
  for (const sample of fixtures.moneyNormalizationSamples.valid) {
    const res = normalizeEgpInput(sample.input);
    assert.equal(res.ok, true, `Expected valid for ${sample.input}`);
    if (res.ok) {
      assert.equal(res.piastres, sample.expectedPiastres);
      assert.equal(res.script, sample.script);
    }
  }

  // Large exact int64 boundary check: 92233720368547758.07 -> 9223372036854775807
  const maxOk = normalizeEgpInput("92233720368547758.07");
  assert.equal(maxOk.ok, true);
  if (maxOk.ok) {
    assert.equal(maxOk.piastres, "9223372036854775807");
  }
});

test("rejects every ambiguous, mixed-script, non-positive, or overflow input", () => {
  for (const sample of fixtures.moneyNormalizationSamples.invalidAmbiguous) {
    const res = normalizeEgpInput(sample.input);
    assert.equal(res.ok, false, `Expected rejection for "${sample.input}"`);
    if (!res.ok) {
      assert.equal(res.errorCode, sample.reason, `Unexpected errorCode for "${sample.input}"`);
    }
  }
});

test("formats positive and negative piastres cleanly in English and Arabic", () => {
  assert.equal(formatPiastres("123450", "en"), "1,234.50 EGP");
  assert.equal(formatPiastres("123450", "ar"), "١٬٢٣٤٫٥٠ ج.م");
  assert.equal(formatPiastres("-200000", "en"), "-2,000.00 EGP");
  assert.equal(formatPiastres("-200000", "ar"), "-٢٬٠٠٠٫٠٠ ج.م");
  assert.equal(sumPiastres(["500000", "1000000", "-50000"]), 1450000n);
});

test("leading zero in a thousands group is ambiguous", () => {
  for (const text of ["0,123.00", "00,123.00", "٠٬١٢٣٫٠٠"]) {
    assert.equal(normalizeEgpInput(text).ok, false);
  }
});
