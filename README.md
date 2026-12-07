# Lucs

Lucs is a Java library and command-line application for indexing and searching documents with Apache Lucene and H2. It extracts text from supported text and code files, PDFs, Microsoft Office, and OpenDocument/OpenOffice files.

## Version 1.1 highlights

- Extracts text from PDF, Microsoft Office, OpenDocument and legacy OpenOffice
  files, as well as text, source code, HTML and CSV.
- Removes HTML markup, scripts and styles, decodes entities, and normalizes
  whitespace in extracted text.
- Indexes files incrementally and in parallel, with progress reporting,
  cancellation and a hidden `.lucs` index folder.
- Supports complex Lucene queries, relevance ranking and paginated results.
- Searches or indexes multiple folders concurrently in the GUI, with built-in
  help for indexing and search syntax.
- Provides a Java API, command-line interface and Windows GUI and CLI packages.

OpenDocument Base forms and reports can contain searchable text, but database
table data is not extracted.

## Requirements

- Java 21 or later
- Maven

## Build

```shell
mvn clean package
```

The executable JAR is created at `dist/lucs.jar`; its runtime dependencies are copied to `dist/lib/`.

## Windows distributions

Run `dist-cmd.bat` to build a self-contained command-line application, or
`dist-gui.bat` to build the graphical interface. Both scripts require JDK 21 or
later, Maven, and WiX Toolset 3.x on Windows. The command-line distribution
includes a console; the GUI distribution does not. Each script analyzes the app
and its dependencies and includes only the Java runtime modules they require.

The outputs are kept separate:

- `dist/cmd/lucs-win.zip` and `dist/cmd/lucs-1.2.0.msi`
- `dist/gui/Lucs-GUI-win.zip` and `dist/gui/Lucs-GUI-1.2.0.msi`

The graphical interface saves and restores the positions and sizes of its windows,
including dialogs and the folder chooser, in `config.ini` in the application's
working directory. The main window, search results, and indexing monitor are
independent maximizable windows. Search results show the highest-ranked matches
first and load further results in batches of 50. Double-clicking a search result
with the left mouse button opens the document in the default application;
double-clicking with the right mouse button opens its folder in the system file
manager with the file selected.

Select multiple folders in the list with Ctrl or Shift, then use `#` to index
them or Search to search them concurrently. Each indexing operation has its own
monitor, and each searched folder has its own results window and pagination.
The indexing monitor closes automatically after a successful run. If errors occur,
indexing continues where possible and the monitor stays open; use `View errors`
to inspect the complete error traces. A stopped run also stays open.
Folders without an index are reported while indexed folders are still searched.
Use the `?` button beside Search for indexing guidance and detailed query syntax
and examples. Use `!` to open Pointel's suggestions page in the default browser.

## API documentation

Generate the HTML Javadocs with:

```shell
mvn javadoc:javadoc
```

Open `target/site/apidocs/index.html` to browse the API. The package also attaches
a Javadoc JAR when building with `mvn package`.

## Command-line usage

Both commands take the folder to index or search. The index is stored in a hidden
`.lucs` subfolder inside it. On Windows, indexing sets the hidden attribute on
new and existing index folders.

### Print the version

```shell
java -jar dist/lucs.jar --version
```

### Create or update an index

```shell
java -jar dist/lucs.jar --index <folder>
```

Indexing scans the folder recursively while extracting document text in parallel.
Pending work and estimated parsing memory are bounded; index updates are serialized.
On subsequent runs, Lucs indexes only new files and files whose size or
modification time changed, removes entries for deleted files, and skips unchanged
files without reading or reindexing them. Changes preserving both size and
modification time are not detected. If either attribute changes during
extraction, it is reported as an error and can be retried on the next run.
If an individual file or directory cannot be read, its error is printed and
indexing continues with accessible files. Existing entries under inaccessible
paths are retained for a later run.
The command reports counts for each successfully processed category.
Each run also saves a timestamped `indexing-*.log` file in the folder's `.lucs`
directory, including per-file outcomes and any errors.

HTML (`.htm` and `.html`) is indexed as text, without markup, scripts, or styles;
character references are decoded. For every format, sequences matching Java's
`\s+` are replaced by one space in extracted text, including line breaks.
Existing entries are refreshed when their file size or modification time changes.

OpenDocument support includes text, spreadsheet, presentation, drawing, chart,
image and formula documents and templates (`.odt`, `.ods`, `.odp`, `.odg`,
`.odc`, `.odi`, `.odf`, `.ott`, `.ots`, `.otp`, `.otg`, `.otc`, `.oti`, `.otf`),
master and web documents (`.odm`, `.oth`), flat XML (`.fodt`, `.fods`, `.fodp`,
`.fodg`), and legacy OpenOffice formats (`.sxw`, `.stw`, `.sxg`, `.sxc`, `.stc`,
`.sxi`, `.sti`, `.sxd`, `.std`, `.sxm`). For Base (`.odb`), document text in
packaged forms and reports can be extracted, but embedded or external database
table data is not read. Encrypted documents are reported as errors.

### Search an index

```shell
java -jar dist/lucs.jar --search <folder> <term> [<term>...]
```

Run `--index` before searching. Results are ordered by Lucene's BM25 relevance score. When multiple terms are supplied without Boolean operators, they are combined with `AND`.

Examples:

```shell
java -jar dist/lucs.jar --index ./documents
java -jar dist/lucs.jar --search ./documents lucene
java -jar dist/lucs.jar --search ./documents lucene AND indexing
java -jar dist/lucs.jar --search ./documents "lucene & indexing"
```

### Boolean operators

The command line and the graphical search box use the same Lucene query syntax. Besides the words `AND`, `OR` and `NOT`, these shortcuts are accepted:

| Type | Meaning | Example |
|------|---------|---------|
| `&` or `&&` | `AND` | `lucene & indexing` |
| `\|` or `\|\|` | `OR` | `lucene \| h2` |
| `!` | `NOT` | `lucene !h2` |

Text inside double quotes is left untouched, so `"rock & roll"` searches for that
phrase. Boolean words must be uppercase. A negative clause needs a positive
clause, for example `lucene AND NOT database`.

### Complex Lucene queries

The GUI and API support Lucene query syntax, including:

| Query | Meaning |
|-------|---------|
| `(lucene OR database) AND search` | Group Boolean clauses |
| `CONTENT:"search engine"` | Match a phrase in extracted text |
| `CONTENT:"search engine"~2` | Match terms within a proximity of two positions |
| `FILE_NAME:report*` | Match a prefix in the file name |
| `CONTENT:lucene~1` | Allow one character edit |
| `CONTENT:[apple TO banana]` | Match terms in a lexicographic range |
| `lucene^2 OR database` | Give the first term more weight |

The searchable fields are `FILE_NAME` and `CONTENT`, and their names are
case-sensitive. Unqualified terms search both fields. Lucene's standard analyzer
tokenizes file names and text, so field searches are not exact whole-string
comparisons. Escape Lucene special characters with `\` when needed.

In the graphical interface, separate ordinary terms without operators are
combined with `AND`; grouped expressions and ranges are kept intact. Within a
single Lucene expression, terms without explicit operators use Lucene's default
`OR`. In the CLI, quote the entire complex query as one argument, and preserve
any internal double quotes according to the shell's quoting rules. Invalid
queries report an error.

## Use as a library

The public API is `br.com.pointel.lucs.Lucs`. `indexFolder(Path)` indexes or updates a folder and returns `IndexStats`; `indexFolder(Path, IndexObserver)` does the same while reporting progress (`onStart`, `onFile` with an `IndexAction`, `onError`, `onFinish`) to an optional observer; `searchFolder(Path, String...)` returns matching files as `SearchResult` values without printing to the console, and `searchFolderPage(Path, offset, limit, String...)` returns one ranked page of matches.

```java
import br.com.pointel.lucs.Lucs;
import java.nio.file.Path;
import java.util.List;

Lucs.IndexStats stats = Lucs.indexFolder(Path.of("documents"));
List<Lucs.SearchResult> results =
        Lucs.searchFolder(Path.of("documents"), "lucene", "h2");
```
