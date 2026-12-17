# Slicing into a Graph Database: Plan

Status: in progress (Dec 2026). Step 1 (the writer) is implemented in `org.gk.slicing.graph`; see
"Writer: implementation notes" below.

## Goal

The slicing tool currently extracts released instances from the curator graph database (gk_central in
Neo4j) and dumps them into a **relational** (MySQL) slice database. The target becomes a **Neo4j graph
database** that uses the same graph model (graph-core `*.CT`) as the curator graph, so it can be read
the same way as gk_central.

## Current pipeline (relational target)

`GraphDBSliceToRelTool.slice()`:

1. `GraphDBInstanceManager.extractInstances()` reads the curator graph through curator-tool-ws
   (`CurationController`) and produces `Map<Long, SimpleInstance>`. Some post-processing already happens
   here on `SimpleInstance` (`handleDeleted`, author name → `Person`, pathway diagram clean-up, ...).
2. `GraphToRelInstanceConvertManager` converts every `SimpleInstance` into a `GKInstance` (`sliceMap`).
3. Post-processing runs on `GKInstance` (`addReleaseStatus`, `fillIncludedLocationForComplex`,
   `fillAttributeValuesForEntitySets`, `copyReviewStatus`, `cleanUpPathwayFigures`,
   `cleanUpNegativePrecedingEvents`, `extractPathwayDiagrams`/Cytoscape conversion, ...).
4. `dumpInstances()` writes row by row to MySQL (9.4 min for a 544k-instance test slice), and then
   `addFrontPage()`, `addReleaseNumber()` and `setStableIdReleased()` write straight to MySQL.

## Decisions

1. **Use `SimpleInstance` throughout; no `GKInstance` intermediate.**
   - The graph → relational conversion layer goes away. That layer is where the recent Integer/Long and
     attribute-renaming bugs were.
   - MySQL is no longer needed at all (no target DB, no `prepareTargetDatabase()`, no relational schema).
     Schema metadata comes from the graph-core classes.
   - `SimpleInstance` attribute names already use graph names.
   - The previous slice (needed by `copyReviewStatus`) will itself be a graph from the next release on.
2. **The graph-writing code lives in slicing-tool, not in graph-importer.** `ReactomeAllInstancesImporter`
   (graph-importer) is a migration tool for MySQL → curator graph. Its mapping rules (labels, edge
   directions, `stoichiometry`/`order` on edges, computed properties) are ported here and rewritten to work
   on `SimpleInstance`. graph-importer stays unchanged and serves as an independent reference
   implementation for validation (D below). slicing-tool already gets graph-core `3.0.3.CT` through
   curator-tool-ws, so the slice uses the same model version as the curator graph.
3. **Write with Neo4j `BatchInserter`** (`neo4j-batch-insert` 4.3.2, the same library that built the
   curator graph). It writes store files directly with no transactions: nodes first, then relationships,
   then deferred constraints/indexes that are built when the server first starts. The 4.3 store opens on the
   `neo4j:4.4-community` server. Community edition allows only one user database per server, so the slice
   runs in its own Neo4j instance/container.
   - Fallback (if the embedded engine conflicts with the Spring Boot 2.7 classpath, or after a move to
     Neo4j 5): write CSV files and load them with `neo4j-admin import`. Both write paths implement the
     same `GraphSink` interface.
   - Not chosen: writing through Bolt/Cypher in batches (roughly 10–50× slower, and needs a running server).

## Writer design (step 1)

Package `org.gk.slicing.graph`:

- `GraphModelMapper`: reads the graph-core domain classes by reflection (cached per class) to produce
  - node labels: class hierarchy plus domain-model interfaces, plus `TopLevelPathway` for top-level pathways;
  - the list of plain properties and relationships per class.
- `SliceGraphWriter`: takes the final `Map<Long, SimpleInstance>` plus `topLevelIDs` and works in
  two passes (nodes, then relationships), with a `dbId` → node-id map.
  - Relationships: collapse repeated references in a `SimpleInstance` list into one edge carrying
    `stoichiometry` (count) and `order` (first position). The same edge-direction rules as the importer:
    `author`, `created`, `modified`, `edited`, `revised`, `reviewed`, `structureModified`,
    `internalReviewed` and `modifiedList` point from the InstanceEdit to the instance; `inferredFrom`
    becomes `inferredTo` in reverse; `reverseReaction`/`equivalentTo` are written once per pair; `modified`
    keeps only the latest InstanceEdit.
  - Computed properties recomputed from the slice: `stId`/`stIdVersion`/`oldStId`, `speciesName`,
    `url`/`databaseName`, `isInDisease`, `isInferred`, `referenceType`, `trivial`, `hasDiagram`
    (+ `diagramWidth`/`diagramHeight`), `taxId`, `orcidId`, `schemaClass`.
  - Value types normalized (Integer vs Long, arrays for multi-valued plain properties).
  - A reference to an instance outside the slice is a **hard error**, not a silent import.
- `GraphSink` with the `BatchInserterSink` implementation (CSV later if needed).

## Writer: implementation notes

Classes: `SliceGraphWriter`, `GraphModelMapper`, `DerivedPropertyCalculator`, `PropertyValues`, `GraphSink`,
`BatchInserterSink` (package `org.gk.slicing.graph`). Dependency added: `org.neo4j:neo4j-batch-insert:4.3.2`.
`trivialMolecules.txt` copied from graph-importer.

- The writer is the inverse of curator-tool-ws `CurationRepository.findInstanceFast()` (the loader used by the
  extraction): relationship types/directions come from the same rules as its `getField2rel()`.
- Change from graph-importer: `reverseReaction`/`equivalentTo` are written as declared (both directions if both
  instances refer to each other). The reader follows OUTGOING edges only, so one edge per pair would lose the
  value of one instance. This showed up as 15 missing `equivalentTo` edges in the first comparison.
- Tests (the pom has `skipTests=true`, so run JUnit directly against `mvn dependency:build-classpath`):
  - `SliceGraphWriterTests`: unit tests with an in-memory sink, plus a round trip through a real BatchInserter store.
  - `SliceGraphWriterIntegrationTests` (manual, needs the local curator graph; run from the slicing-tool directory
    so `.env` is found): extracts Autophagy, writes it in the same JVM as the curator-tool-ws Spring context
    (no classpath conflicts), reads the store back and diffs every node/edge against the source graph
    (`target/slice-graph-it/diff.txt`).

First comparison (Autophagy + species, extraction only, Dec 14 2026): 29,708 nodes and 98,792 relationships;
writing took 0.6 s and flushing the store 2.2 s. Remaining differences, all explained:

| Difference | Cause |
|---|---|
| 232 references to instances not in the slice (`created`/`modified`/`modifiedList` → InstanceEdit, `author` → Person) | **Extraction gap**: instances added through the deleted/update-tracker paths are put in the slice without `extractReferences()`. The relational slice stored these as dangling DB_IDs. To fix in extraction (closure pass). |
| 358 `renderedInstance` edges only in source | Intended: removed by `GraphDBInstanceManager.cleanUpRenderedInstanceInPD()`. |
| `stIdVersion` differs (3) | Stale in the source: the StableIdentifier version was increased but the node property not updated. The slice value is the correct one. |
| `url`/`databaseName` only in slice (GO terms, Compartment, some reference entities) | The source is inconsistent: e.g. only 21k of 154k ReferenceGeneProduct/ReferenceIsoform nodes have `url`, and no GO term has one. The writer computes them uniformly. |
| `moleculeType` only in source (reference entities) | Written by some later process to exactly the reference entities that lack `url`. Constant per class (Protein, Entity, Chemical, ChemicalDrug). Not derivable from a SimpleInstance. |
| `deletedStId` only in source (5,371 DeletedInstance) | Not derivable from a SimpleInstance. |
| `modifiedList` `order` differs (3) | Only the absolute value differs; the relative order is the same. The diff tool should compare rank. |
| `Person.orcidId` only in slice (1) | Computed from a crossReference added after the migration. |

### Follow-up fixes (Dec 14 2026)

- **Extraction closure:** `GraphDBInstanceManager.closeReferences()` runs at the end of `extractInstances()`. It pulls
  every referenced non-Event instance that is missing, with its own references. Missing Events are logged, not
  pulled (the writer rejects them). On Autophagy it added 27 InstanceEdits, 9 Persons and 25 Species (30,080
  instances in total); the writer now runs in strict mode with no missing references.
- **Copied graph-only properties:** `SourcePropertyReader` reads `deletedStId` and `moleculeType` from the source
  graph; `SliceGraphWriter.setCopiedProperties()` writes them (the slice's own values win). They are kept out of the
  SimpleInstance attributes because the relational conversion rejects unknown attributes.
- **`moleculeType` (Dec 15): no longer copied, and not computed.** graph-core sets it in the constructors of the
  ReferenceEntity classes (ReferenceGeneProduct/ReferenceIsoform: Protein; ReferenceDNASequence/ReferenceRNASequence:
  Entity; ReferenceMolecule: Chemical; ReferenceTherapeutic: ChemicalDrug; commit f12af5c). So in the curator graph
  only nodes saved through curator-tool-ws (Spring Data Neo4j) have it, and those lost `url`/`databaseName`, which is
  why the two sets are complementary. The website (pathway browser molecule tab) reads it to choose the structure
  viewer. Decision: the slice does not carry it. Computing it from graph-core per class is possible later.

## Validation D, stage 1: direct graph vs graph converted from a relational slice (Dec 14 2026)

One extraction (Autophagy + species, 30,080 instances), no post-processing, dumped two ways:

- **A:** `SliceGraphWriter` → `direct.db` (0.66 s + 2 s flush).
- **B:** the unchanged relational path (`GraphToRelInstanceConvertManager`, `dumpInstances()`, `addFrontPage()`)
  into the MySQL database `test_graph_slice_compare_20261214` (36 s), then graph-importer
  (`ReactomeAllInstancesImporter`, compiled from the current source, run with graph-core 3.0.3.CT) → `converted.db` (44 s).

Compared with `GraphComparator` (labels, every property, every relationship with stoichiometry and order rank):

| Difference | Explanation |
|---|---|
| 5,371 `DeletedInstance.deletedStId` only in A | Copied from the source graph on purpose; the relational slice has no data to derive it. |
| 246 `moleculeType` only in A (reference entities) | Same: copied from the source graph (no longer, see above). |
| 15 `equivalentTo` only in A | All 15 are the reverse direction of a pair graph-importer writes only once (checked). Intended change, see above. |

Everything else is identical: the same 30,080 nodes, labels and property values (including all derived properties),
and the same relationships with the same stoichiometry and order.

How to repeat it (from `target/slice-compare`, with the Neo4j settings of `.env` in the environment):
1. `RelationalVsGraphSliceComparisonTests` (JUnit): extracts, writes `direct.db`, creates and fills the MySQL
   database (`RELATIONAL_DB_NAME` in the test, must not exist).
2. graph-importer: `org.reactome.server.graph.Main -d <that database> -n $PWD/converted.db ...`, with graph-core
   3.0.0.CT replaced by 3.0.3.CT on its classpath.
3. `org.gk.slicing.graph.GraphComparator direct.db converted.db diff.txt`.

Stage 2, after the post-processing port: the full old `slice()` vs the full new pipeline, same method.

## Post-processing port (step 2)

Port each `GKInstance` step to `SimpleInstance`, one at a time:

| Step | Where it lives now |
|---|---|
| `addReleaseStatus` | `SlicingEngine` |
| `fillIncludedLocationForComplex` | `SlicingEngine` |
| `fillAttributeValuesForEntitySets` | `SlicingEngine` |
| `copyReviewStatus` | `StarSystemHelper` (previous slice read with plain Cypher) |
| `cleanUpPathwayFigures` | `SlicingEngine` |
| `cleanUpNegativePrecedingEvents` | `SlicingEngine` |
| diagram extraction, Cytoscape conversion, `cleanUpRepresentedPathways` | `GraphDBSliceToRelTool` |
| front page → `TopLevelPathway`, `_Release`, `StableIdentifier.released` | `SlicingEngine` / `GraphDBSliceToRelTool` |

`resetEmptyDatetimeInInstanceEdits` was only a MySQL workaround and is dropped.

### Status (Dec 14 2026)

Ported in `org.gk.slicing.graph.SlicePostProcessor` (unit tests: `SlicePostProcessorTests`):

| Old (GKInstance) | New (SimpleInstance) | Note |
|---|---|---|
| `addReleaseStatus` | `addReleaseStatus(lastReleaseDate)` | Cycle guard added in the hasEvent recursion. |
| `fillIncludedLocationForComplex` | same name | |
| `fillAttributeValuesForEntitySets` | same name | All new values are computed from the values before the step; the old code read nested sets in hash order while overwriting them. |
| `copyReviewStatus` (StarSystemHelper) | `copyReviewStatus(PreviousSliceReader)` | `MySQLPreviousSliceReader` for a relational previous slice (this release), `StorePreviousSliceReader` for a graph one: reads its store files directly, no Neo4j server. |
| `cleanUpPathwayFigures`, `cleanUpNegativePrecedingEvents` | same names | |
| `addReleaseNumber` | `addRelease(number, date)` | In memory; dbId = largest in the slice + 1 (the relational slice got the next auto-increment, the same). |
| `setStableIdReleased` (slice part) | `setStableIdReleased()` | Setting it in the source stays in GraphDBInstanceManager. |
| `addFrontPage` | — | The writer's TopLevelPathway class. |
| `extractPathwayDiagrams` (GraphDBSliceToRelTool) | `extractPathwayDiagrams(cytoscapeDir, xmlDir, converter, failOnConversionError)` | Layout from the Cytoscape JSON if edited, otherwise from the one-time XML export (see "Pathway diagrams" below) instead of MySQL. In graph mode the diagram XML is written into `<slicingDiagramDir>/<diagramDbId>.xml` files, not into the graph. |

**Per-step check against the old code** (`PostProcessingEquivalenceTests`, manual): one extraction is copied down both
paths, and after each step the attributes it touches are compared on every instance, plus which instances are in the
slice. Results, with `reactome_97_plus_i` as the previous slice:

- Autophagy + Circadian clock (97,796 instances): no differences. Changes made by each step: 64 release statuses,
  917 includedLocations, 757 EntitySet compartments, 1 figure list, 46 NegativePrecedingEvents removed;
  copyReviewStatus changed nothing.
- Signal Transduction (205,414 instances), to exercise copyReviewStatus: no differences. 23 release statuses,
  2,268 includedLocations, 1,674 EntitySet compartments, 2 review statuses restored (five stars), 9 figure lists,
  35 NegativePrecedingEvents removed.
- Diagram step (added Dec 15): no differences in representedPathway, storedATXML, width, height. Autophagy +
  Circadian clock: 4 diagrams from Cytoscape JSON, 18 from the XML export, 4 changed by removing unreleased events.
  Signal Transduction: 2 from Cytoscape JSON, 108 from the XML export, 53 changed. The XML comparison ignores
  `nextId` (next free id for objects added in an editor): it comes from a process-wide counter, so it depends on
  the diagrams processed before; both values are above every id in the diagram.
  - The old diagram step needs an EMPTY relational slice database for its lookups, as in the real pipeline
    (`-DconversionDbName`, default `test_graph_slice_empty_20261215`).

## Pathway diagrams

Where a diagram's layout lives in curation (curator-tool-ws, front end `diagram-editor.service.ts`):

| Diagram | Layout source |
|---|---|
| Edited since the migration | `diagram_cytoscape_dir/<diagramDbId>.json` (Cytoscape) |
| Not edited | `diagram_graph_dir/<diagramDbId>.json` + `.graph.json`: pathway-browser JSON generated by diagram-converter, converted to Cytoscape in TypeScript (`ngx-reactome-diagram`) |
| Neither | opened as an empty diagram |

There is no Java converter from the pathway-browser JSON, so for unedited diagrams the slice uses the XML these files
were generated from: `DiagramXmlExporter` exported `storedATXML` once from the last relational gk_central into
`<diagramDbId>.xml` files (1,611 files, 31 MB; locally `web_curator_tool/diagram/xml`). `storedATXML` is frozen since
the migration (edits go to Cytoscape JSON), so the export is complete. The relational database is no longer needed
for diagrams. (curator-tool-ws `PathwayDiagramRenderedInstanceBackfillRunner` still reads `storedATXML` from MySQL
and could read the export instead.)

**Check of the export against the graph folder** (local copy, Dec 15 2026; a one-off script compared object ids,
reactomeIds and positions of each XML with its `diagram_graph_dir/<diagramDbId>.json`):

| Result | Diagrams |
|---|---|
| Same layout (all objects shifted by one offset, applied by diagram-converter) | 1,347 |
| Same, except reaction/link positions: diagram-converter puts an edge's position at its backbone midpoint | 196 |
| Objects in the XML only: 29 unreleased or deleted events (removed by the slicer anyway), 5 reactions drawn as pathway nodes (dropped by diagram-converter), 22 links/notes attached to them | 37 |
| Edited (Cytoscape JSON used) | 15 |
| No graph-folder file: 12 represent no pathway, 3 unreleased pathways, 1 released (9828965 Trans-zeatin biosynthesis) | 16 |

So no unedited diagram's layout differs from what the editor shows. Also: 11 diagrams created after the migration
have neither XML nor (locally) Cytoscape JSON; 2 of them represent released pathways (rice K+/Na+ homeostasis,
stomata movement). Check them on the server: without a Cytoscape file they would have no layout and be dropped.

`PathwayDiagramSlicingHelper.removeDoNotReleaseEvents()` now works on any representation of the slice through a
`SliceLookup` (in the slice? released?); the relational path keeps its behavior.

### Reading diagram layouts: `DiagramLayoutSource`

`org.gk.slicing.graph.DiagramLayoutSource` holds the conventions, so that other projects (curator-tool-ws,
diagram-converter and other release tools) can read diagram layouts the same way. It should move into a shared library
once it is clear which projects use it.

| Convention | Value |
|---|---|
| Diagram id | PathwayDiagram dbId, as in curator-tool-ws (Cytoscape and graph-folder files) |
| XML file | `<xmlDir>/<dbId>.xml`: exactly the old `storedATXML` string, UTF-8, line endings kept |
| Folders in this format | the one-time export (`diagramXmlFolder`) and a slice's diagram folder (`slicingDiagramDir`) |
| Precedence on the curation side | `<cytoscapeDir>/<dbId>.json` (edited in the curator tool) over the XML; a slice's folder has no Cytoscape files |
| Parsing | `readDiagram()` = reactome-base `DiagramGKBReader.openDiagram(xml)`; or `readXml()` for the raw string, e.g. for diagram-converter's `ProcessFactory.createProcess(xml, id)` |

API: `xmlFile(dbId)`, `hasXml(dbId)`, `readXml(dbId)`, `readDiagram(dbId)`, `getCytoscapeFile(dbId)`, and the static
`writeXml(dir, dbId, xml)` used by `DiagramXmlExporter` and graph mode. Unit tests: `DiagramLayoutSourceTests`.

The local export (1,611 files, 35 MB, MD5-checked against `storedATXML` in `gk_central_070926_before_migration`) is
packed for the server as `web_curator_tool/diagram/diagram_xml_gk_central_070926.tgz` (unpacks into `xml/`).

## Graph mode (Dec 15 2026)

`sliceTarget=graph` (in `slicingTool.prop` or `--sliceTarget graph` on the command line): `SlicingEngine.main()`
hands over to `GraphDBSliceToGraphTool` before any MySQL connection. Extraction, `SlicePostProcessor` steps (in the
old order), the Release instance, `StableIdentifier.released`, copied properties, then `SliceGraphWriter` into a new
database directory. The default is still the relational mode.

New properties:

| Property | |
|---|---|
| `sliceTarget` | `graph` for this mode |
| `slicingGraphDir` | database directory to create (must not exist or be empty) |
| `slicingDiagramDir` | directory for the diagram XML files, `<PathwayDiagram dbId>.xml` (must not exist or be empty). Written after the database; the XML is kept out of the graph so that it is as thin as the production graph, which has no diagram XML either. |
| `diagramXmlFolder` | the `DiagramXmlExporter` output |
| `previousSliceGraphDir` | optional: previous slice as a graph database directory; otherwise `previousSliceDb*` (MySQL) if `previousSliceDbName` is set. (`needUpdateTrackers` is not used in graph mode.) |

Shared with the relational mode: `releaseTopicsFileName`, `speciesFileName`, `releaseNumber`, `releaseDate`,
`lastReleaseDate`, `cytoscapeJSJsonFolder`, `failOnCytoscapeConversionError`, `setReleasedInStableIdentifier`.
Not used: `dbHost`/`dbName`/... (source MySQL), `slicingDb*`, `needUpdateTrackers`.

With `setReleasedInStableIdentifier=true`, `released` is set in the slice before writing, and in the source curator
graph after the slice has been written (as the relational mode does), for the StableIdentifiers that were not
released. They are recorded first: the slice's instances are the extraction cache, so
`GraphDBInstanceManager.setReleasedInStableIdentifiers()` would otherwise find them all released already and skip them.

### Validation D, stage 2: full pipelines (Dec 15 2026)

Same settings (`topics_test.txt` = Autophagy, previous slice `reactome_97_plus_i`), both modes run through
`SlicingEngine.main()`:

- **Graph mode** → `slice.db`: 30,081 nodes, 100,070 relationships; 46 s in total (extraction 39 s, post-processing
  1 s, writing 4 s).
- **Relational mode** → MySQL `test_graph_slice_full_20261215` (83 s, of which `dumpInstances()` 39 s), then
  graph-importer (45 s).

`GraphComparator`, graph mode (A) vs converted relational slice (B):

| Difference | Explanation |
|---|---|
| Release node: dbId 10005076 in A, 10005077 in B | The same instance ("97 on 2026-04-02"). The relational mode gives the next DB_ID to the FrontPage first, then to `_Release`; there is no FrontPage in the graph. |
| 5,371 `deletedStId`, 246 `moleculeType` only in A | Copied from the curator graph on purpose. `moleculeType` is no longer copied (Dec 15), so it is gone from this list. |
| 9 `PathwayDiagram.storedATXML` only in A | graph-importer does not import it (no such field in graph-core). Compared separately with `storedATXML` in the MySQL slice: all 9 identical (8 exactly, 1 except `nextId`).. Since then (Dec 15) the XML is in diagram files instead; the files are byte-identical to it. |
| 15 `equivalentTo` only in A | graph-importer writes one edge per pair. |

Everything else is identical, including all post-processing results.

### First full graph-mode slice (Dec 16 2026)

All 34 topics of `topics.txt`, local curator graph, `-Xmx10g`, previous slice `gk_central_070926_before_migration`
(as in `slicingTool.prop`), `setReleasedInStableIdentifier=false`.

| Stage | Result | Time |
|---|---|---|
| Extraction | 724,106 instances (closure added 23 InstanceEdits, 1 Person, 3 Species; no missing Events) | 526 s |
| Post-processing | 964 diagrams (11 from Cytoscape JSON, 953 from the XML export; 162 changed by the release filter; none dropped), 442 NEW + 70 UPDATED events, 5,624 includedLocations, 6,905 EntitySet compartments, 0 review statuses copied, 53 figure lists, 3 NegativePrecedingEvents removed, Release (dbId 10005365) | 4 s |
| Writing | 724,104 nodes, 3,259,283 relationships, no missing references; `deletedStId` copied for 5,371 | 21 s |
| Total | 547 MB database + 964 diagram files (25 MB) | 9.2 min |

Peak memory 5.3 GB. The writer's 2 warnings are InstanceEdits 1598218 and 1598219 (2006), which have no displayName
and no author in the curator graph itself (44 such InstanceEdits there). Extraction is now ~95% of the time; the
relational mode's `dumpInstances()` alone took 9.4 min for a 544k-instance slice.

### Batched extraction (Dec 17 2026)

The extraction loaded every instance with its own two queries (its class, then the instance: curator-tool-ws
`findInstanceFast()`), one at a time, about 1.45 million sequential round trips for a full slice: 10 min locally,
30+ min on the server, where each round trip costs a few milliseconds. Now `GraphDBInstanceManager.prefetch()` loads
the instances of each step in batches of 1,000 through curator-tool-ws `CurationService.findInstancesFast()` (one
query for the classes, one per class; `findInstanceFast()` is the same code with one dbId). The traversal rules are
unchanged; the reference walk and the event tree go one level at a time so that each level is one batch. Anything a
batch does not return is still loaded one at a time, as before.

Full slice, same topics, before and after: extraction 600 s -> 106 s, total 10.6 -> 2.2 min; 727,704 instances
loaded in 863 batches, none one at a time. `GraphComparator`: no differences (724,104 nodes, 3,259,283
relationships); the 964 diagram files are identical.

## Running the slice database

Neo4j Community edition has one user database per server, not per machine. Slicing itself needs only the curator
graph server: the slice is written as store files, the comparisons and the previous slice (`StorePreviousSliceReader`)
read store files directly. To serve the slice (release QA and later steps, curator-tool-ws, website), run it on its
own server, e.g. a second container next to the curator one in `curator-tool-ws/docker/docker-compose.yml`:

```yaml
  neo4j-slice:
    image: neo4j:4.4-community          # same version as the curator graph
    container_name: neo4j_reactome_slice
    ports:
      - "27687:7687"                    # Bolt
      - "27474:7474"                    # Browser
    environment:
      NEO4J_AUTH: "neo4j/<password>"
      NEO4J_dbms_default__database: slice.db
      # Store written by BatchInserter: transaction logs are in the database directory
      NEO4J_dbms_recovery_fail__on__missing__files: "false"
      NEO4J_unsupported_dbms_tx__log_fail__on__corrupted__log__files: "false"
    volumes:
      - /home/gwu/docker/neo4j-slice/data:/data   # slice.db goes in data/databases/
      - /home/gwu/docker/neo4j-slice/logs:/logs
```

**Checking each step:** extraction is shared, so one run can send the same `SimpleInstance` map down both
paths: (deep copy via `cloneInstance()` → `GKInstance` → old step) and (`SimpleInstance` → new step).
Convert both results to a common form and compare them per step. The deep copy is required because the
current converter shares list objects between the two representations.

## Validation

- **A. Graph diff tool.** Writes a sorted text dump of a graph keyed by `dbId`: each node (labels and
  properties) and each edge (source `dbId`, type, target `dbId`, `order`, `stoichiometry`). Any two graphs
  are compared by diffing their dumps. B and D use it.
- **B. Slice vs source curator graph (every release, main check).** Every slice node is a copy of a source
  node, so diff the slice against gk_central restricted to the slice's `dbId`s. Every difference must fall
  into an expected category: edges to instances that weren't sliced, `releaseStatus`, review-status
  changes, `Complex.includedLocation`, filled `EntitySet` members, Cytoscape-converted diagram XML,
  `StableIdentifier.released`, `Person` created from author names, `_Deleted` replacements, removed
  `NegativePrecedingEvent`s, `TopLevelPathway` labels, `_Release`. Anything else is a bug. A stricter later
  version: each post-processing step records its changes, and the recorded changes and the differences must
  match exactly.
- **C. Checks on the slice graph alone (every release, cheap Cypher).** Node count per label matches class
  counts in the slice map; all constraints/indexes ONLINE (`BatchInserter` checks uniqueness only
  afterwards); `TopLevelPathway` = topics list; `_Release` present; every `Event` has `_doRelease` true;
  curator-tool-ws can load a sample of instances from the slice.
- **D. Old vs new pipeline (one-off acceptance).** On the same topics: old pipeline (MySQL slice → original
  graph-importer) vs new pipeline (`SimpleInstance` → `SliceGraphWriter`), diffed with A. Only extraction
  is shared, so a clean diff tests the post-processing port and the writer together. Keep the old path
  runnable until this is clean on a full slice.

## Order of work

1. Writer (`GraphModelMapper`, `SliceGraphWriter`, `BatchInserterSink`), plus a check that the embedded
   batch inserter and the curator-tool-ws Spring context work in one process. Done.
2. Graph diff tool (A). Done (`CanonicalGraph`, `GraphComparator`).
3. Post-processing port with per-step comparison. Done.
4. Graph mode (`sliceTarget=graph`): done, see "Graph mode".
5. Acceptance D on `topics_test.txt` (done, stage 2 above), then a full slice (to do).
6. B and C in every release; then remove `GraphToRelInstanceConvertManager`, `dumpInstances`/`storeInstance`
   and the MySQL settings.

## Open questions

- Target model assumed to be the curator graph (`*.CT`), not the release/website graph
  (`ReactomeBatchImporter`).
- Neo4j version for the slice: 4.4 assumed. Moving to 5.x favours the CSV + `neo4j-admin import` path.
