import assert from "node:assert/strict";
import test from "node:test";
import {
  applyCatalogUpdate,
  buildCorruptCatalogCandidate,
  createInitialCatalogStore,
  PRIMARY_CATALOG,
  REQUIRED_SAMPLE_COPY,
  restorePreviousCatalog,
  translate,
  validateCatalog
} from "../src/catalog.js";

test("primary catalog validates cleanly with 100% EN/AR parity and exact required copy", () => {
  const result = validateCatalog(PRIMARY_CATALOG);
  assert.equal(result.valid, true);
  assert.deepEqual(result.missingEnKeys, []);
  assert.deepEqual(result.missingArKeys, []);
  assert.deepEqual(result.mismatchedRequiredCopy, []);

  for (const item of REQUIRED_SAMPLE_COPY) {
    assert.equal(translate(PRIMARY_CATALOG, "en", item.key), item.en);
    assert.equal(translate(PRIMARY_CATALOG, "ar", item.key), item.ar);
  }
});

test("rejects corrupt catalog update and restores previous verified catalog cleanly", () => {
  const initial = createInitialCatalogStore();
  assert.equal(initial.active.catalogVersion, "1.0.0");

  const recovered = applyCatalogUpdate(initial, buildCorruptCatalogCandidate());
  assert.equal(recovered.recoveredFromError, true);
  assert.equal(recovered.active, initial.active);
  assert.equal(validateCatalog(initial.previous).valid, true);
  const updated = applyCatalogUpdate(initial, { ...initial.active, catalogVersion: "1.1.0" });
  assert.equal(applyCatalogUpdate(updated, {}).active.catalogVersion, "1.1.0");
  assert.equal(restorePreviousCatalog(updated).active.catalogVersion, "1.0.0");
  assert.equal(
    translate(recovered.active, "ar", "environment.simulated"),
    "محاكاة · لا تُستخدم أموال حقيقية"
  );

  const restoredAgain = restorePreviousCatalog(initial);
  assert.equal(restoredAgain.active.catalogVersion, "0.9.0");
});
