# parquet

Pure-Blood Apache Parquet reader and streaming writer (`namespace parquet`) with Thrift
TCompactProtocol metadata, row-group statistics pruning, and bounded allocation guards. The core
works on byte slices and buffers; `parquet.io` adds files through `std.sys.Fs`.

**Status:** early (alpha) · `caps: []` (no host I/O; `parquet.io` needs `.Fs`) · zero `unsafe` · zero FFI · promoted from
the Blood Parquet benchmark reader

## Usage

Callers supply the file bytes as a `[u8]` slice (for example, read or memory-mapped via
`std.sys.Fs` in the calling application). Only the requested columns' chunks are decoded.

```blood
fn sum_price_for_region(file: [u8], region_id: i64) -> parquet.FilterSumResult fails { parquet.Error } {
    let meta = parquet.read_metadata_slice(file)?
    let region_col = parquet.find_column(meta, "region")?
    let price_col = parquet.find_column(meta, "price")?
    let preds: Vec<parquet.Predicate> = Vec.new()
    preds.push(parquet.Predicate {
        col_index: region_col,
        op: .Eq,
        value: .Int { v: region_id },
    })
    let sum_cols: Vec<u64> = Vec.new()
    sum_cols.push(price_col)
    parquet.filter_sum_slice(file, meta, preds, sum_cols)?
}
```

Other entry points over `[u8]`:

- `parquet.read_metadata_slice(file)` — validates header/trailer `PAR1` magic and parses the Thrift footer without reading data pages.
- `parquet.sum_column_slice(file, meta, col_idx)` — exact 128-bit signed sum (`I128`), non-null count, and null count for `INT32` / `INT64` columns.
- `parquet.stats_column_slice(file, meta, col_idx)` — exact count, nulls, and min/max across `INT32`, `INT64`, `DOUBLE`, and `BYTE_ARRAY` columns.
- `parquet.row_group_can_match(meta, rg_idx, preds)` / `parquet.stats_can_match(st, num_rows, leaf, pred)` — conservative row-group pruning checks.

For unsigned integer columns, sums and comparisons use the full unsigned value.
Integer predicate literals are signed 64-bit values. For non-null unsigned values,
`has_uint` marks exact `min_uint` and `max_uint` bounds. The signed fields
`min_int` and `max_int` are also available (`has_int`) when both bounds fit in `i64`.

### Reading rows

`read_column_slice` decodes one column of one row group into a `Column`: one slot per row, with
`is_null(row)`, `i32s()`, `i64s()`, `f64s()` and `bytes_at(row)`. A caller with positioned reads
fetches `footer_range` and `column_chunk_range` instead of the whole file and decodes with
`parse_footer` and `read_column_chunk`. `parquet.io.FileReader` does exactly that:

```blood
fn sum_ids(path: str) -> i64 needs { std.sys.Fs } fails { std.sys.IoError, parquet.Error } {
    let r = parquet.io.FileReader.open(path)?
    defer parquet.io.FileReader.close(move r)
    let id = parquet.find_column(r.metadata(), "id")?
    let total: i64 = 0
    for g in 0..r.num_row_groups() {
        for v in r.read_column(g, id)?.i64s() { total += v }
    }
    total
}
```

### Writing

`Writer` appends finished bytes to a caller-owned buffer, one row group per call. Store and clear
the buffer after each call and memory stays at about one row group plus the footer.
`parquet.io.FileWriter` does this for a file: it writes under a temporary name beside the target, and
`finish` syncs it and renames it into place, so the target path never holds a partial file.

```blood
fn write_two_groups(path: str) needs { std.sys.Fs } fails { std.sys.IoError, parquet.Error } {
    let w = parquet.io.FileWriter.create(path, [
        parquet.Column.Spec { name: "id", phys_type: .Int64, is_optional: false, encoding: .DeltaBinaryPacked },
        parquet.Column.Spec { name: "digest", phys_type: .FixedLenByteArray, type_length: 2 },
    ], parquet.Writer.Options {})?
    defer parquet.io.FileWriter.close(move w)
    for first in [0i64, 2i64] {
        let digest = parquet.Column.fixed(2)
        digest.push_bytes([1u8, 2u8])
        digest.push_null()
        w.write_row_group([parquet.Column.from_i64s([first, first + 1]), move digest])?
    }
    w.finish()?
}
```

- Data pages are always `DataPageV2`; every chunk carries null count and min/max statistics.
- `.RleDictionary` (the default) falls back to `PLAIN` for a chunk whose dictionary would exceed
  `dictionary_bytes` or save nothing.
- `std.compress.zstd` has one compression level, so `ZSTD` pages cannot trade time for size.
- A row group that does not match the schema is refused before any byte is written.
- After a failed write a `FileWriter` stays closed: every later call fails with `WriterClosed`.
- `column_spec` repeats a column of an existing file. Annotations other than strings, integers
  and timestamps come back as `LogicalType.Other`, which the writer refuses.

## Modules

- `thrift.blood` — `Error`, exact two's-complement `I128`, allocation bounds (`MAX_THRIFT_DEPTH`, `MAX_FOOTER_BYTES`, `MAX_PAGE_BYTES`, `MAX_RG_ROWS`, `MAX_PAGE_VALUES`, `MAX_LIST_LEN`), and TCompactProtocol cursor/decoder.
- `meta.blood` — Parquet Thrift metadata types (`FileMetaData`, `RowGroup`, `ColumnChunk`, `PageHeader`, `Statistics`, `LeafColumn`) and footer/page-header parsers.
- `snappy.blood` — pure-Blood raw Snappy block decompressor (with 22x expansion-ratio guard) and page codec dispatch reusing `std.compress.zstd` and `std.compress.gzip`.
- `encoding.blood` — selection/null bitsets, RLE/Bit-Packed hybrid decoder, SWAR dictionary-code filter and sum kernels, and `DELTA_BINARY_PACKED` decoder.
- `column.blood` — `Column` (owned, row-aligned values with a validity bitmap), `Column.Spec` and `LogicalType`.
- `writer.blood` — `Writer`: validation, dictionary pages, RLE/bit-packed and delta encoders, statistics, footer.
- `reader.blood` — pure byte-slice reader (`read_metadata_slice`, `sum_column_slice`, `stats_column_slice`, `filter_sum_slice`), dictionary pushdown, late materialization, row-group pruning, and `read_column_slice` / `read_column_chunk`.
- `io/` — package `parquet.io` (`caps: [.Fs]`): `FileReader` and `FileWriter`.

## Supported vs Missing

| Area | Supported | Missing |
|---|---|---|
| Direction | Reads (`[u8]` slices, single chunks, positioned file reads) and streaming writes by row group | Appending to an existing file |
| Pages | Flat Parquet V1 (`DataPage`) and V2 (`DataPageV2`); writes V2 only | Nested schemas, `REPEATED` columns, external `file_path` chunks |
| Metadata | Thrift TCompactProtocol footer and page headers, `FileMetaData.column_orders` | Bloom filters, Parquet `ColumnIndex` / `OffsetIndex` |
| Repetition | `REQUIRED` and `OPTIONAL` (definition-level null bitmaps) | Repetition levels (`REPEATED`) |
| Physical types | `INT32`, `INT64`, `DOUBLE`, `BYTE_ARRAY`; `FIXED_LEN_BYTE_ARRAY` in column reads, pruning and writes (sums over `INT32`/`INT64` into `I128`) | `BOOLEAN`, `FLOAT`, `INT96`, `DECIMAL` decoding; `FIXED_LEN_BYTE_ARRAY` in `stats` and `filter_sum` |
| Encodings | `PLAIN`, `PLAIN_DICTIONARY`, `RLE_DICTIONARY`, `RLE` and legacy `BIT_PACKED` def levels, `DELTA_BINARY_PACKED` (`INT32`/`INT64`); writes `PLAIN`, `RLE_DICTIONARY`, `DELTA_BINARY_PACKED` | `DELTA_LENGTH_BYTE_ARRAY`, `DELTA_BYTE_ARRAY`, `BYTE_STREAM_SPLIT` |
| Compression | `UNCOMPRESSED`, `SNAPPY`, `ZSTD` (`std.compress.zstd`), `GZIP` (`std.compress.gzip`); writes `UNCOMPRESSED` and `ZSTD` | `LZ4`, `LZ4_RAW`, `BROTLI`, `LZO` |
| Statistics pruning | Row-group min/max pruning (requires `TYPE_DEFINED_ORDER` and modern `min_value`/`max_value`; signed integers, finite `DOUBLE` excluding `!=`, and lexicographic `BYTE_ARRAY` and `FIXED_LEN_BYTE_ARRAY`; skips unsigned integers and `DECIMAL`/`INTERVAL`/`UUID`; NaN-safe; prunes empty/all-null row groups) plus exported `stats_can_match` helper | Automatic per-page statistics pruning, unsigned min/max pruning |
| Integrity & security | Bounded Thrift nesting, footer/page/list/row-group size limits, expansion-ratio guard, duplicate-dictionary and signed-zero handling | Page CRC verification, modular encryption |
| Query API | Metadata inspection, exact `sum`, exact `stats`, predicate `filter_sum`, whole-column reads per row group | Row-range reads inside a row group |
