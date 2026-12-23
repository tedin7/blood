# bson

BSON 1.1 documents in pure Blood (`namespace bson`): an owned value tree, a zero-copy reader over
encoded bytes, a bounded encoder and decoder, ObjectId, decimal128 text and JSON conversion.
No `unsafe`, no FFI; depends on `std` only.

## Example

```blood
let order = bson.Doc.new()
    .with_field("_id", .ObjectId(bson.ObjectId.parse("507f1f77bcf86cd799439011")?))
    .with_field("paid", .Bool(true))
    .with_field("lines", .Array([.Int32(2), .Int32(3)]))
let bytes = bson.encode(order)?

// Owned: easy to read and change.
let copy = bson.decode(bytes)?
let lines = copy.get_array("lines")

// Raw: nothing is copied or allocated until asked for.
let raw = bson.RawDoc.new(bytes)?
let paid = raw.find("paid")?

let text = raw.to_json(.Simple)?
// {"_id":"507f1f77bcf86cd799439011","paid":true,"lines":[2,3]}
```

## Types

- `Value` — one case per BSON type: `Double`, `String`, `Document(Doc)`, `Array(Vec<Value>)`,
  `Binary`, `ObjectId`, `Bool`, `DateTime` (milliseconds), `Null`, `Regex`, `Int32`, `Timestamp`,
  `Int64`, `Decimal128` (16 raw bytes), `JavaScript`, `MinKey`, `MaxKey`.
- `Doc` — ordered fields. Repeated keys are kept; lookups (`get_view`, `get_str`, `get_i64`,
  `get_f64`, `get_bool`, `get_doc`, `get_array`, `get_datetime`, `get_object_id`) see the first one.
  `get_i64` accepts `Int32`, `Int64` and whole doubles; `get_path("a.0.b")` walks documents and arrays.
- `RawDoc` — a view over encoded bytes with `find`, `find_path`, `iter`, `to_doc` and JSON output.
  Its strings are `[u8]`; `RawValue.as_str` checks them and copies.
- `ObjectId` — `parse`, `to_hex`, `seconds`, `millis`; `ObjectId.Generator` makes many ids and may be
  shared between tasks.

## Reading untrusted bytes

Every entry point returns `bson.Error { kind, at }` instead of trapping. Documents are limited to
16 MiB (`MAX_BYTES`) and 100 levels (`MAX_DEPTH`); lengths are checked against their frame before
anything is read, and text must be valid UTF-8.

`RawDoc.new` and `parse_prefix` check only the outer frame. Each element is checked when the reader
reaches it, and `find` skips the others by their length; call `validate` to check everything.

The deprecated types are read, not written: `Undefined` becomes `Null`, `Symbol` becomes `String`,
`DbPointer` becomes a `{$ref, $id}` document. Code with scope is readable through `RawDoc` only;
`decode` refuses it with `Unsupported`.

## JSON

`to_json` / `write_json` take a `JsonForm`:

- `.Simple` — the text `JSON.stringify` produces for the values the MongoDB Node.js driver returns:
  ObjectIds as hex strings, dates as ISO 8601 with milliseconds, numbers as JavaScript prints them,
  keys in JavaScript's order (array indexes first; a repeated key once, with its last value).
- `.Relaxed` and `.Canonical` — Extended JSON v2.

`parse_json` reads plain JSON and both Extended JSON modes. A plain number without fraction or
exponent becomes `Int32`, `Int64` or, past that range, `Double`.

Differences from the Node.js driver in `.Simple` form:

- `Int64` keeps all its digits past 2^53; the driver returns a `Long` object there.
- A non-canonical `Decimal128` bit pattern (never written by drivers) reads as zero, as the
  specification says.

## Limitations

- No derive: build and read documents by hand.
- `Doc` lookups are linear.
- No text is borrowed from encoded bytes as `str`.

## Tests

`blood test pkg/bson`. The expected bytes were produced with PyMongo and the simple JSON with the
Node.js driver.
