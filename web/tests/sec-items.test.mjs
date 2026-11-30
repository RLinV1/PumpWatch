import assert from "node:assert/strict";
import { test } from "node:test";
import { SEC_8K_ITEMS, itemLabel } from "../lib/sec-items.ts";

test("known 8-K item codes read with their SEC names", () => {
  assert.equal(itemLabel("2.02"), "2.02 Results of Operations and Financial Condition");
  assert.equal(itemLabel("1.01"), "1.01 Entry into a Material Definitive Agreement");
  assert.equal(itemLabel("9.01"), "9.01 Financial Statements and Exhibits");
  assert.equal(Object.keys(SEC_8K_ITEMS).length, 33);
  assert.ok(Object.values(SEC_8K_ITEMS).every((n) => n.length > 0 && !/[–—]/.test(n)));
});

test("unknown or odd 8-K codes show the raw code", () => {
  for (const code of ["9.99", "toString", "constructor", "hasOwnProperty", "__proto__", ""]) assert.equal(itemLabel(code), code);
});
