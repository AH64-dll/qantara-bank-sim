import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { normalizeEgpInput, formatPiastres } from "../../clients/shared/build/test-js/clients/shared/src/money.js";

const cases = JSON.parse(readFileSync(new URL("../fixtures/money-inputs.json", import.meta.url)));
for (const locale of ["ar", "en"]) {
  const rows = cases.filter(row => row.locale === locale);
  assert.equal(rows.length, 12);
  for (const { text, piastres } of rows) {
    const result = normalizeEgpInput(text);
    assert.equal(result.ok ? result.piastres : null, piastres, JSON.stringify({ locale, text }));
    if (result.ok) {
      assert.deepEqual(result.money, { currency: "EGP", piastres });
      for (const display of ["ar", "en"]) {
        const formatted = formatPiastres(piastres, display, { showCurrency: false });
        assert.equal(normalizeEgpInput(formatted).piastres, piastres, formatted);
      }
    }
  }
}
console.log("Verified 24 independent EGP inputs and bilingual round trips.");
