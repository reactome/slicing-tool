# Viewing a slice in the pathway browser

`slice-viewer.sh` lets you look at a slice (the graph database the slicing tool writes in graph mode) in the
Reactome pathway browser on your own Mac, before it is released: pathways, diagrams, details of every entity.

It runs four things on your computer, all reachable from your computer only:

| What | Where | Made from |
|---|---|---|
| The slice database (Neo4j, in Docker) | http://localhost:27474 | a copy of the slice |
| content-service (the data the website shows) | http://localhost:8686 | `content-service` |
| The diagram files | http://localhost:8090 | made from the slice's diagram XML |
| The pathway browser | **http://localhost:4300/PathwayBrowser/** | `WebsiteAngular` |

The slice itself is never changed: the viewer works on a copy in its own folder (`WORK_DIR`).

## One-time setup

You need a Mac with at least 16 GB of memory and about 10 GB of free disk space.

### 1. Install the tools

Open the **Terminal** app and install, if you do not have them yet:

1. **Xcode command line tools** (git, python3): `xcode-select --install`
2. **Docker Desktop**: https://www.docker.com/products/docker-desktop/ — start it once and let it finish starting.
   In its Settings > Resources, give it at least 6 GB of memory.
3. **Java 11**: Temurin 11 from https://adoptium.net/ (check with `java -version`).
4. **Maven**: `brew install maven` if you use Homebrew, otherwise https://maven.apache.org/download.cgi
5. **nvm** (installs the right Node.js for the website):
   `curl -o- https://raw.githubusercontent.com/nvm-sh/nvm/v0.40.3/install.sh | bash`, then close and reopen Terminal.

### 2. Get the Reactome projects

In Terminal (adjust the folders if you keep your code elsewhere; then also change them in `slice-viewer.conf`):

```
mkdir -p ~/git/reactome
cd ~/git
git clone -b curator-tool https://github.com/reactome/graph-core.git
git clone -b curator-tool https://github.com/reactome-pwp/diagram-converter.git
cd ~/git/reactome
git clone -b main https://github.com/reactome/slicing-tool.git
git clone -b master https://github.com/reactome/curator-tool-ws.git
git clone -b curator-tool https://github.com/reactome/content-service.git
git clone -b curator-tool https://github.com/reactome/WebsiteAngular.git
```

| Project | Branch |
|---|---|
| graph-core | `curator-tool` |
| diagram-converter | `curator-tool` |
| slicing-tool | `main` |
| curator-tool-ws | `master` |
| content-service | `curator-tool` |
| WebsiteAngular | `curator-tool` |

### 3. Settings

```
cd ~/git/reactome/slicing-tool/viewer
cp slice-viewer.conf.example slice-viewer.conf
open -e slice-viewer.conf
```

Set `SLICE_DB_DIR` and `SLICE_DIAGRAM_DIR` to the slice you were given (its database folder, usually `slice.db`,
and its diagram folder, usually `diagrams`). Check the project folders. Save the file.

### 4. Build everything

```
./slice-viewer.sh setup
```

The first time takes 10–20 minutes (it downloads libraries and builds the projects). Run it again after updating
the projects (`git pull`).

## Every time

1. Start **Docker Desktop** and wait until it says it is running.
2. In Terminal:
   ```
   cd ~/git/reactome/slicing-tool/viewer
   ./slice-viewer.sh start
   ```
   The browser opens the pathway browser when everything is ready. The first start of a slice takes longer
   (5–15 minutes): it copies the slice and makes its diagram files and analysis file. Later starts reuse them.
3. When you are done: `./slice-viewer.sh stop`

`./slice-viewer.sh status` shows what is running. To view another slice, change `SLICE_DB_DIR` and
`SLICE_DIAGRAM_DIR` in `slice-viewer.conf`, then `stop` and `start`.

## What works, what does not

Works: the pathway overview, the event hierarchy, pathway diagrams, entity and reaction details, participants,
literature, diagram downloads (PNG/SVG).

Not available locally (hidden or shows an error, the rest of the page keeps working): search, analysis, interactors,
SBML export with layout. EHLD illustrations, icons and figures are loaded from curator.reactome.org /
newcurator.reactome.org (so they show what is published there, not the slice).

A few diagrams may fail to convert (listed in `logs/diagram-conversion.log`); those pathways show no diagram.

## If something goes wrong

Each program writes a log in `WORK_DIR/<slice name>/logs/`: `content-service.log`, `diagram-conversion.log`, `diagram-files.log`,
`analysis-file.log`, `website.log`. The slice database's log: `docker logs reactome-slice-viewer`.

| Message | What to do |
|---|---|
| Docker is not running | Start Docker Desktop and wait until it is running. |
| Port ... is already in use | Another program uses it. Stop that program, or change the port in `slice-viewer.conf` (content-service must stay on 8686). |
| Run ./slice-viewer.sh setup first | Run setup. |
| A build fails in setup | Check that each project is on the branch in the table above, then run setup again. |
| The page is empty or keeps loading | Wait (the website compiles on its first start), then reload. Check `logs/website.log` and `logs/content-service.log`. |

To start a slice from scratch (new copy, new diagram and analysis files), stop the viewer and delete its folder in
`WORK_DIR`.

## How it works (for developers)

- **Slice database:** `docker run neo4j:4.4-community` on a copy of the slice. The slice's `Release` node also gets the
  `DBInfo` label (in the copy), which content-service and the analysis builder read the version from.
- **Diagram files:** `org.gk.slicing.SliceDiagramJsonGenerator` runs curator-tool-ws's `PathwayDiagramService`
  (the code that writes the pathway-browser files when a curator saves a diagram) against the slice database, for each
  `<PathwayDiagram dbId>.xml` of the slice, after filling in the current display names. No MySQL.
- **Analysis file:** analysis-core's builder (`org.reactome.server.analysis.core.Main`) run against the slice database,
  with content-service's libraries minus search and exporters. content-service needs it for `/data/eventsHierarchy`.
- **content-service:** its `curator-tool` branch (graph-core 3.0.3.CT), run with `--mysql.enabled=false` (MySQL is
  only used by the SBML export) and this folder's `logback.xml`.
- **Website:** `ng serve --configuration curator-local` (content-service at `http://localhost:8686`), with
  `proxy.slice-viewer.template.json` sending `/download/current/diagram/*` to the local diagram files.
