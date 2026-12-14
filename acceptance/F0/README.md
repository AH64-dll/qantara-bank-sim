# F0 acceptance cases

Hand-authored, independent decode expectations for the two examples in
[API.md](../../API.md). No production code was used to derive them.

## Harness contract

`cases.json` is a JSON array. Each case is
`{"name", "fixture", "path", "value", "valid"}`:

- `fixture` is `"payroll"` for the `POST /v1/payroll` example or `"event"`
  for the posted event example.
- `path` is a nested path in the loaded fixture. Array indexes are strings
  (`"0"`), and every key in the path already exists in the fixture.
- The harness sets that path to `value`, decodes the result, and checks
  that decoding succeeds exactly when `valid` is `true`.

Fixtures (copied from API.md):

- Payroll: `items[0].amount` is `{"currency":"EGP","piastres":"300000"}` —
  3,000 EGP expressed in piastres.
- Event: `{"type":"payment.posted.v1","version":2,"businessDate":"2026-03-01", ...}`.

## Rationale

- **Piastres, valid:** positive integer ASCII-digit strings in int64 range:
  `"1"`, `"300000"`, `"9007199254740993"` (2^53 + 1, beyond float53 exact
  integers, so it must survive as a string), and `"9223372036854775807"`
  (int64 max).
- **Piastres, invalid:** `"0"` (not positive) and `"-1"` (negative);
  JSON numbers `300000` / `12.5` (wrong type — money is a string) and the
  fractional string `"12.50"`; leading/trailing whitespace and a trailing
  newline; exponent form `"3e5"`; Arabic-Indic digits `"٣٠٠٠٠٠"` (not
  ASCII); leading zero `"0300000"`; overflow `"9223372036854775808"`
  (int64 max + 1); `""` and `null`.
- **Currency:** only the fixture currency `"EGP"` is valid; `"USD"`, `""`,
  and `null` are invalid.
- **Items:** an empty `items` array is invalid — a payroll with no items
  has nothing to post.
- **Event type:** only `"payment.posted.v1"` is valid for this fixture;
  `"payment.posted.v2"` and an unknown type are invalid.
- **Event version:** a positive JSON integer (`1` is valid); `0`, `-1`,
  the string `"2"`, the fraction `2.5`, and `null` are invalid.
- **Business date:** a real Gregorian calendar date in zero-padded
  `YYYY-MM-DD` (`"2026-03-01"` and leap day `"2024-02-29"` are valid).
  Invalid: `"2026-02-29"` (2026 is not a leap year), `"2026-13-01"`,
  `"2026-04-31"`, non-zero-padded `"2026-3-01"`, slash separators, a full
  datetime, `""`, `null`, and the JSON number `20260301`.

Only obvious, unambiguous values are used; no case depends on locale,
time zone, or implementation-specific parsing quirks.

## Check

```sh
python3 -m json.tool acceptance/F0/cases.json > /dev/null
```

## Signed close interoperability

Run `./verify F0` from the repository root. The suite also checks the four
documented API examples, including the Branch B shortage against the independent
payroll fixture. Each clean build runs 191 decode vectors and 32 signed close
cases per language. See `vectors.json` under the run's evidence directory for
the expected and observed snapshot decisions.

`day.mjs` creates disposable Ed25519 keys and a separate trusted context
for each synthetic test. Java, Go and TypeScript receive the public key.
They verify the signed document against the expected run, period, date,
revision, cutoff, policy, source digest, signer, key ID and ordered active
books. Four positive examples cover conventional, Islamic, dual-book and
zero-activity days. The negative examples include correctly signed documents
with invalid accounting or mismatched context. The dual-book case uses
18,446,744,073,709,551,616 piastres to detect integer truncation.

The build compares decision files across clean runs. Keys and signatures
change between runs. The header and digest are fixtures. D2 must derive the
trusted values from the sealed period and authorized key registry.
