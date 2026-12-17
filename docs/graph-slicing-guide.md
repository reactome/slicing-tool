# Slicing into a graph database: how to run it

How to run the slicing tool in graph mode (`sliceTarget=graph`), what to configure, and how to check the result.
Background and design: [graph-slice-plan.md](graph-slice-plan.md). To browse a slice in the pathway browser:
[../viewer/README.md](../viewer/README.md).

## What graph mode does

Without MySQL: the slicing tool extracts the released content from the curator graph (Neo4j), post-processes it
(release status, includedLocation, EntitySet compartments, review status, figure and NegativePrecedingEvent clean-ups,
pathway diagrams, the Release instance), and writes:

| Output | What it is |
|---|---|
| `slicingGraphDir` (e.g. `.../slice_97/slice.db`) | The slice, a Neo4j 4.4 database directory in the curator ("CT") graph model, written directly as store files (no server needed to write it). |
| `slicingDiagramDir` (e.g. `.../slice_97/diagrams`) | The slice's pathway diagram XML, one `<PathwayDiagram dbId>.xml` per diagram (the old `storedATXML`, unreleased events removed). Kept out of the graph, like in the production graph. |

The relational mode (`sliceTarget=mysql`, the default) is unchanged.

## 1. New parameters

Set in `src/main/resources/slicingTool.prop`, or on the command line as `--name value` (command line wins).

| Parameter | Required | Meaning |
|---|---|---|
| `sliceTarget` | yes, for graph mode | `graph`: slice into a graph database. `mysql` or unset: the relational mode. |
| `slicingGraphDir` | yes | The slice database directory to create. Must not exist or be empty (checked before the extraction starts). |
| `slicingDiagramDir` | yes | The directory for the diagram XML files. Must not exist or be empty. |
| `diagramXmlFolder` | yes | The diagram XML exported once from the last relational gk_central (see 2.2). Used for diagrams never edited in the curator tool. |
| `previousSliceGraphDir` | no | The previous slice as a graph database directory, for copying higher review statuses. If not set, the relational previous slice (`previousSliceDb*`) is used when `previousSliceDbName` is set; with neither, no review status is copied (logged). Read directly from the store files: no Neo4j server needed, but the directory must not be in use by one. |
| `defaultPersonId` | with `setReleasedInStableIdentifier=true` | The Person for the InstanceEdit created when StableIdentifiers are set released in the curator graph. |

Existing parameters graph mode uses: `releaseTopicsFileName`, `speciesFileName`, `releaseNumber`, `releaseDate`,
`lastReleaseDate`, `cytoscapeJSJsonFolder`, `failOnCytoscapeConversionError`, `setReleasedInStableIdentifier`
(+ `previousSliceDb*` if `previousSliceGraphDir` is not set).

Not used in graph mode: the source MySQL (`dbHost`, `dbName`, `dbUser`, `dbPwd`, `dbPort`), the slice MySQL
(`slicingDb*`), and `needUpdateTrackers`/`uploadUpdateTrackersToSource` (UpdateTrackers are not created).
In both modes the previous slice is used for review statuses whenever it is configured, whatever `needUpdateTrackers`
says.

## 2. How to configure

### 2.1 Connection to the curator graph

As for the relational mode with the graph source: the extraction runs curator-tool-ws inside the slicing tool, which
reads `.env` in the **working directory** (run from the slicing-tool folder):

```
NEO4J_URI=bolt://localhost:7687
NEO4J_USER=neo4j
NEO4J_PASSWORD=...
DATASOURCE_URL=...   DATASOURCE_USER=...   DATASOURCE_PASSWORD=...   (curator-tool-ws's H2 database)
```

The database name is curator-tool-ws's `spring.data.neo4j.database` (`graph.db`).

### 2.2 Diagram XML (once per server)

Since the migration, diagram edits are saved as Cytoscape JSON (`cytoscapeJSJsonFolder`); `storedATXML` in the last
relational gk_central is frozen. Export it once into files:

```
java -cp target/classes:$(cat target/slicing-tool.cp) org.gk.slicing.graph.DiagramXmlExporter \
     src/main/resources/slicingTool.prop /path/to/diagram/xml
```

(`dbHost`/`dbName`/... in the property file: the last relational gk_central, e.g.
`gk_central_070926_before_migration`.) An export of that database is available as
`diagram_xml_gk_central_070926.tgz` (1,611 files, unpacks into `xml/`). Set `diagramXmlFolder` to the folder.

For each diagram the slicer uses `<cytoscapeJSJsonFolder>/<dbId>.json` if the diagram was edited in the curator tool,
otherwise `<diagramXmlFolder>/<dbId>.xml`; a diagram with neither is dropped (logged). The file conventions are in
`org.gk.slicing.graph.DiagramLayoutSource`.

### 2.3 Example (`slicingTool.prop`)

```
sliceTarget=graph
slicingGraphDir=/data/slices/slice_97/slice.db
slicingDiagramDir=/data/slices/slice_97/diagrams
diagramXmlFolder=/data/diagram/xml
cytoscapeJSJsonFolder=/data/diagram/cytoscape
releaseTopicsFileName=topics.txt
speciesFileName=Species.txt
releaseNumber=97
releaseDate=2026-04-02
lastReleaseDate=2026-03-15
# For the first graph release, the previous (relational) slice:
previousSliceDbHost=localhost
previousSliceDbName=reactome_97_plus_i
previousSliceDbUser=...
previousSliceDbPwd=...
previousSliceDbPort=3306
# From the next release on, instead:
#previousSliceGraphDir=/data/slices/slice_97/slice.db
setReleasedInStableIdentifier=true
defaultPersonId=140537
```

### 2.4 Build and run

```
cd slicing-tool
mvn -q -DskipTests compile
mvn -q dependency:build-classpath -Dmdep.outputFile=target/slicing-tool.cp
java -Xmx10g -cp target/classes:$(cat target/slicing-tool.cp) org.gk.slicing.SlicingEngine
```

- `slicingTool.prop` and the topic/species files are read from the classpath (`target/classes`): after editing them,
  run `mvn -q process-resources` (or `compile`) again. Command-line `--name value` options need no rebuild, e.g.
  `... org.gk.slicing.SlicingEngine --sliceTarget graph --slicingGraphDir /data/slices/slice_98/slice.db`.
- Full slice (34 topics, Dec 17 2026, on a laptop with a local Neo4j): 2.2 min (extraction 106 s, writing 23 s), about
  3 GB of memory. The extraction loads instances from the curator graph in batches of 1,000 (one query for their
  classes, one per class), so its time depends mostly on the number of queries, not on the latency to Neo4j
  (before batching it made two queries per instance: 10 min locally, 30+ min on the server).
- With `setReleasedInStableIdentifier=true`, StableIdentifiers are set released in the curator graph **after** the
  slice has been written.

## 3. How to check the output

### 3.1 The log

| Line | Check |
|---|---|
| `Extraction: N instances` | Roughly as expected (full slice Dec 2026: 724,106). |
| `Reference closure completed. Instances added directly: {...}` | Instances pulled in because something referred to them. |
| `References to Events not in the slice (...)` | Should not appear. If it does, the writer rejects the slice (see below). |
| `extractPathwayDiagrams: Diagrams: X from Cytoscape JSON, Y from archived XML, ... removed: ... with no layout [...]` | Diagrams dropped for lack of a layout are listed. |
| `N Cytoscape JSON diagram file(s) could not be converted` | The archived XML was used for them, so recent drawing changes are missing. With `failOnCytoscapeConversionError=true` this stops the run. |
| `addReleaseStatus: N NEW, M UPDATED`, `copyReviewStatus: N pathways changed`, ... | One line per post-processing step. |
| `Slice graph written: N nodes, M relationships ... Warnings: W, missing references: 0, skipped attributes: 0` | Missing references must be 0 (the writer fails otherwise). Skipped attributes should be 0. Warnings: instances without a displayName (2 InstanceEdits in the curator graph, Dec 2026). |
| `Wrote N diagram XML files` | N = the number of diagrams kept. |

If the writer finds references to instances outside the slice it stops before writing any data and lists them.
`slicingGraphDir` then holds an empty store and `slicingDiagramDir` nothing: delete `slicingGraphDir` before running
again (the tool refuses a directory that is not empty).

### 3.2 Open the slice in Neo4j

The slice directory is a Neo4j 4.4 database. Serve it with its own Neo4j server (Community edition has one user
database per server), e.g. Docker, on a **copy** (the server changes the store when it opens it):

```
mkdir -p /tmp/neo4j-slice/data/databases && cp -R /data/slices/slice_97/slice.db /tmp/neo4j-slice/data/databases/
docker run -d --name neo4j-slice -p 127.0.0.1:27687:7687 -p 127.0.0.1:27474:7474 \
  -e NEO4J_AUTH=neo4j/<password> -e NEO4J_dbms_default__database=slice.db \
  -e NEO4J_dbms_recovery_fail__on__missing__files=false \
  -e NEO4J_unsupported_dbms_tx__log_fail__on__corrupted__log__files=false \
  -e NEO4J_dbms_allow__upgrade=true \
  -v /tmp/neo4j-slice/data:/data neo4j:4.4-community
```

(The password must not start with `-`.) Then, in the browser (http://localhost:27474) or cypher-shell:

| Query | Expected |
|---|---|
| `SHOW DATABASES` | `slice.db` online |
| `MATCH (n) RETURN count(n)` / `MATCH ()-[r]->() RETURN count(r)` | The counts in the log |
| `SHOW INDEXES YIELD name, state WHERE state <> 'ONLINE' RETURN *` | Empty, except the Taxon.taxId uniqueness constraint (FAILED: duplicated taxIds in the curator graph itself, e.g. Dengue virus as both Taxon and Species). A FAILED dbId or stId constraint means duplicates: investigate. |
| `MATCH (p:TopLevelPathway) RETURN count(p)` | The number of topics |
| `MATCH (r:Release) RETURN r` | One node: the release number and date |
| `MATCH (d:PathwayDiagram) RETURN count(d)` | The number of diagram XML files |

### 3.3 Browse it

`viewer/slice-viewer.sh start` (see [viewer/README.md](../viewer/README.md)) shows the slice in the pathway browser:
hierarchy, pathway details, diagrams.

### 3.4 Compare (optional, for changes to the slicer)

| Tool | What it compares |
|---|---|
| `org.gk.slicing.graph.GraphComparator <dirA> <dirB> <out>` | Two database directories node by node and relationship by relationship (e.g. this slice vs the previous one). |
| `SliceGraphWriterIntegrationTests` | An extracted slice vs the curator graph. |
| `RelationalVsGraphSliceComparisonTests` | The graph slice vs the graph converted from a relational slice of the same extraction (graph-importer). |
| `PostProcessingEquivalenceTests` | Each post-processing step vs its relational version. |

Known, expected differences from the relational pipeline: the Release node's dbId (no FrontPage in the graph),
`deletedStId` (copied from the curator graph; the relational path loses it), `equivalentTo` written in both
directions, the diagram XML in files.

## 4. Using the slice downstream

- **Previous slice of the next release:** set `previousSliceGraphDir` to this slice's `slicingGraphDir` (or a copy not
  in use by a server).
- **content-service and the analysis builder** read the database version from a `DBInfo` node, which the slice does
  not have; the slice viewer adds the `DBInfo` label to the slice's Release node in its working copy.
- **Diagram files for the pathway browser** (`<stId>.json`, `.graph.json`): `org.gk.slicing.SliceDiagramJsonGenerator
  <slicingDiagramDir> <output>` with the slice served by Neo4j (`SLICE_NEO4J_URI`, `SLICE_NEO4J_PASSWORD`, ...).
  diagram-converter still reads `storedATXML` from MySQL.
- **Release steps that read diagram XML** should read `<slicingDiagramDir>/<PathwayDiagram dbId>.xml`
  (`DiagramLayoutSource`).
