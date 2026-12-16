#!/bin/bash
# slice-viewer.sh: view a slice (graph database written by the slicing tool in graph mode) in the Reactome pathway
# browser on this computer. See README.md in this folder.
#
#   ./slice-viewer.sh setup    once, and again after updating the Reactome projects
#   ./slice-viewer.sh start    start everything for the slice in slice-viewer.conf and open the browser
#   ./slice-viewer.sh stop     stop everything
#   ./slice-viewer.sh status   show what is running
#
# Written for the bash that comes with macOS (3.2).

set -u

VIEWER_DIR="$(cd "$(dirname "$0")" && pwd)"
CONF="$VIEWER_DIR/slice-viewer.conf"
CONTAINER=reactome-slice-viewer
NEO4J_IMAGE=neo4j:4.4-community
NODE_MAJOR=24

say()  { printf '\n==> %s\n' "$*"; }
info() { printf '    %s\n' "$*"; }
warn() { printf '    WARNING: %s\n' "$*"; }
fail() { printf '\nERROR: %s\n\n' "$*" >&2; exit 1; }

load_conf() {
    [ -f "$CONF" ] || fail "No settings file. Copy slice-viewer.conf.example to slice-viewer.conf in $VIEWER_DIR and adjust the paths."
    # shellcheck disable=SC1090
    . "$CONF"
    TOOLS="$WORK_DIR/tools"
    SLICE_NAME="$(basename "$(dirname "$SLICE_DB_DIR")")"
    WORK="$WORK_DIR/$SLICE_NAME"
    LOGS="$WORK/logs"
    PIDS="$WORK_DIR/pids"
    PASSWORD_FILE="$WORK/neo4j-password.txt"
}

need_cmd() {
    command -v "$1" >/dev/null 2>&1 || fail "'$1' is not installed. $2"
}

use_node() {
    [ -s "$HOME/.nvm/nvm.sh" ] || fail "nvm is not installed. See README.md (Prerequisites)."
    # shellcheck disable=SC1091
    . "$HOME/.nvm/nvm.sh"
    nvm use "$NODE_MAJOR" >/dev/null 2>&1 || fail "Node $NODE_MAJOR is not installed. Run: ./slice-viewer.sh setup"
}

check_branch() {
    local dir="$1" branch="$2" current
    [ -d "$dir/.git" ] || fail "$dir is not a git checkout. See README.md (Prerequisites)."
    current="$(git -C "$dir" branch --show-current)"
    [ "$current" = "$branch" ] || warn "$dir is on branch '$current', expected '$branch'."
}

port_in_use() {
    lsof -nP -iTCP:"$1" -sTCP:LISTEN >/dev/null 2>&1
}

# wait_until <seconds> <description> <command...>: retry the command every 3 seconds
wait_until() {
    local seconds="$1" what="$2" waited=0
    shift 2
    while ! "$@" >/dev/null 2>&1; do
        [ "$waited" -ge "$seconds" ] && return 1
        sleep 3
        waited=$((waited + 3))
    done
    info "$what: ready"
}

# cypher <query> [database]: run a Cypher query in the slice database (password read from a file, not passed
# on any command line)
cypher() {
    NEO4J_PW="$(cat "$PASSWORD_FILE")" python3 -I - "$1" "${2:-slice.db}" "$NEO4J_HTTP_PORT" <<'PY'
import sys, os, json, base64, urllib.request
query, db, port = sys.argv[1], sys.argv[2], sys.argv[3]
auth = base64.b64encode(("neo4j:" + os.environ["NEO4J_PW"]).encode()).decode()
req = urllib.request.Request("http://localhost:%s/db/%s/tx/commit" % (port, db),
                             data=json.dumps({"statements": [{"statement": query}]}).encode(),
                             headers={"Content-Type": "application/json", "Authorization": "Basic " + auth})
result = json.load(urllib.request.urlopen(req, timeout=30))
if result["errors"]:
    print(result["errors"], file=sys.stderr)
    sys.exit(1)
for row in result["results"][0]["data"]:
    print("\t".join(str(v) for v in row["row"]))
PY
}

slice_db_online() {
    [ "$(cypher "SHOW DATABASE \`slice.db\` YIELD currentStatus RETURN currentStatus" system 2>/dev/null)" = "online" ]
}

url_ok() {
    curl -s -f -o /dev/null "$1"
}

# start_background <name> <directory> <command...>: run a command in its own process group, output to a log file
start_background() {
    local name="$1" dir="$2"
    shift 2
    mkdir -p "$PIDS" "$LOGS"
    ( cd "$dir" && exec "$@" ) > "$LOGS/$name.log" 2>&1 &
    echo $! > "$PIDS/$name"
}

stop_background() {
    local name="$1" pid
    [ -f "$PIDS/$name" ] || return 0
    pid="$(cat "$PIDS/$name")"
    if kill -0 "$pid" 2>/dev/null; then
        # The whole process group (e.g. npx -> ng serve -> its workers)
        kill -TERM -- "-$pid" 2>/dev/null || kill -TERM "$pid" 2>/dev/null
        info "stopped $name"
    fi
    rm -f "$PIDS/$name"
}

# ------------------------------------------------------------------------------------------------- setup

# install_if_missing <project dir> <artifact path in the Maven repository> <version>
install_if_missing() {
    local dir="$1" artifact="$2" version="$3" name
    name="$(basename "$artifact")"
    if ls "$HOME/.m2/repository/$artifact/$version/$name-$version.jar" >/dev/null 2>&1; then
        info "$name $version: already installed"
        return
    fi
    say "Building $name $version"
    ( cd "$dir" && mvn -q -DskipTests install ) || fail "$name build failed."
}

cmd_setup() {
    load_conf
    say "Checking the tools"
    need_cmd docker "Install Docker Desktop (https://www.docker.com/products/docker-desktop/)."
    need_cmd java "Install Java 11 (e.g. Temurin 11 from https://adoptium.net/)."
    need_cmd mvn "Install Apache Maven (https://maven.apache.org/download.cgi)."
    need_cmd git "Install the Xcode command line tools: xcode-select --install"
    need_cmd python3 "Install the Xcode command line tools: xcode-select --install"
    need_cmd curl "curl should come with macOS."
    need_cmd lsof "lsof should come with macOS."
    java -version 2>&1 | head -1 | sed 's/^/    /'
    [ -s "$HOME/.nvm/nvm.sh" ] || fail "nvm is not installed. See README.md (Prerequisites)."

    say "Checking the Reactome projects"
    check_branch "$GRAPH_CORE_DIR" curator-tool
    check_branch "$DIAGRAM_CONVERTER_DIR" curator-tool
    check_branch "$SLICING_TOOL_DIR" main
    check_branch "$CURATOR_TOOL_WS_DIR" master
    check_branch "$CONTENT_SERVICE_DIR" curator-tool
    check_branch "$WEBSITE_DIR" curator-tool

    say "Installing Node $NODE_MAJOR for the website (nvm)"
    # shellcheck disable=SC1091
    . "$HOME/.nvm/nvm.sh"
    nvm install "$NODE_MAJOR" >/dev/null || fail "nvm install $NODE_MAJOR failed."
    info "Node $(nvm version "$NODE_MAJOR")"

    mkdir -p "$TOOLS"
    # The curator-model ("CT") libraries are not published: build them unless they are already installed
    install_if_missing "$GRAPH_CORE_DIR" org/reactome/server/graph/graph-core 3.0.3.CT
    install_if_missing "$DIAGRAM_CONVERTER_DIR" org/reactome/server/diagram/diagram-converter 3.0.11.CT

    say "Building curator-tool-ws (used to make the diagram files)"
    ( cd "$CURATOR_TOOL_WS_DIR" && mvn -q -DskipTests install ) || fail "curator-tool-ws build failed."

    say "Building the slicing tool"
    ( cd "$SLICING_TOOL_DIR" && mvn -q -DskipTests compile &&
      mvn -q dependency:build-classpath -Dmdep.outputFile="$TOOLS/slicing-tool.cp" ) || fail "slicing-tool build failed."

    say "Building content-service"
    ( cd "$CONTENT_SERVICE_DIR" && mvn -q -DskipTests package ) || fail "content-service build failed."
    # The analysis file builder runs from content-service's libraries, without the ones that need a search server
    rm -rf "$TOOLS/analysis-lib"
    mkdir -p "$TOOLS/analysis-lib"
    ( cd "$TOOLS/analysis-lib" && unzip -q -j "$CONTENT_SERVICE_DIR/target/ContentService.jar" 'BOOT-INF/lib/*' &&
      rm -f search-core-*.jar diagram-exporter-*.jar event-pdf-*.jar reaction-exporter-*.jar fireworks-exporter-*.jar sbml-exporter-*.jar ) ||
        fail "Cannot prepare the analysis builder."

    say "Preparing the website (this takes a few minutes the first time)"
    use_node
    ( cd "$WEBSITE_DIR" && npm ci && npm run generate:indices && npm run stage:content && npm run build:libs ) \
        > "$TOOLS/website-setup.log" 2>&1 || fail "Website preparation failed. See $TOOLS/website-setup.log"

    say "Getting the Neo4j image"
    docker info >/dev/null 2>&1 || fail "Docker is not running. Start Docker Desktop, wait until it is running, and try again."
    docker image inspect "$NEO4J_IMAGE" >/dev/null 2>&1 || docker pull "$NEO4J_IMAGE" || fail "Cannot get $NEO4J_IMAGE."

    say "Setup done. Now run: ./slice-viewer.sh start"
}

# ------------------------------------------------------------------------------------------------- start

start_database() {
    say "Slice database"
    mkdir -p "$WORK/neo4j/data/databases" "$WORK/neo4j/logs"
    if [ ! -d "$WORK/neo4j/data/databases/slice.db" ]; then
        info "Copying the slice into $WORK/neo4j (the slice itself is not changed)"
        cp -R "$SLICE_DB_DIR" "$WORK/neo4j/data/databases/slice.db" || fail "Cannot copy $SLICE_DB_DIR"
    fi
    if [ ! -s "$PASSWORD_FILE" ]; then
        # New password: the user database must be created again with it
        rm -rf "$WORK/neo4j/data/databases/system" "$WORK/neo4j/data/transactions/system"
        ( umask 077; python3 -I -c "import secrets, string; a = string.ascii_letters + string.digits; print(''.join(secrets.choice(a) for _ in range(24)))" > "$PASSWORD_FILE" )
    fi
    docker rm -f "$CONTAINER" >/dev/null 2>&1
    NEO4J_AUTH="neo4j/$(cat "$PASSWORD_FILE")" docker run -d --name "$CONTAINER" \
        -p "127.0.0.1:$NEO4J_BOLT_PORT:7687" -p "127.0.0.1:$NEO4J_HTTP_PORT:7474" \
        -e NEO4J_AUTH \
        -e NEO4J_dbms_default__database=slice.db \
        -e NEO4J_dbms_recovery_fail__on__missing__files=false \
        -e NEO4J_unsupported_dbms_tx__log_fail__on__corrupted__log__files=false \
        -e NEO4J_dbms_allow__upgrade=true \
        -e NEO4J_dbms_memory_heap_max__size="$NEO4J_HEAP" \
        -e NEO4J_dbms_memory_pagecache_size="$NEO4J_PAGECACHE" \
        -v "$WORK/neo4j/data:/data" -v "$WORK/neo4j/logs:/logs" \
        "$NEO4J_IMAGE" >/dev/null || fail "Cannot start the Neo4j container."
    wait_until 300 "Neo4j (http://localhost:$NEO4J_HTTP_PORT, user neo4j, password in $PASSWORD_FILE)" slice_db_online ||
        fail "The slice database did not come online. See: docker logs $CONTAINER"
    # content-service and the analysis builder read the database's version from a DBInfo node. In the curator model
    # DBInfo is a kind of Release, so the slice's Release becomes it (in this copy only).
    cypher "MATCH (r:Release) WHERE NOT r:DBInfo SET r:DBInfo, r.name = '$SLICE_NAME', r.checksum = 0" >/dev/null ||
        warn "Cannot set the DBInfo node."
}

make_diagram_files() {
    local out="$WORK/diagram-json" status
    if [ -d "$out" ] && [ -n "$(ls -A "$out" 2>/dev/null)" ]; then
        info "Diagram files: already made ($out)"
        return
    fi
    say "Making the diagram files (a few minutes)"
    [ -s "$TOOLS/slicing-tool.cp" ] || fail "Run ./slice-viewer.sh setup first."
    rm -rf "$out"
    # Run from the work folder, so that no other project's .env settings are picked up
    ( cd "$WORK" && SLICE_NEO4J_URI="bolt://localhost:$NEO4J_BOLT_PORT" SLICE_NEO4J_DATABASE=slice.db \
        SLICE_NEO4J_PASSWORD="$(cat "$PASSWORD_FILE")" \
        java "-Xmx$TOOLS_HEAP" -cp "$SLICING_TOOL_DIR/target/classes:$(cat "$TOOLS/slicing-tool.cp")" \
        org.gk.slicing.SliceDiagramJsonGenerator "$SLICE_DIAGRAM_DIR" "$out" ) > "$LOGS/diagram-conversion.log" 2>&1
    status=$?
    if [ "$status" -eq 2 ]; then
        warn "Some diagrams could not be converted; they will not show. See $LOGS/diagram-conversion.log"
    elif [ "$status" -ne 0 ]; then
        fail "Making the diagram files failed. See $LOGS/diagram-conversion.log"
    fi
    info "Diagram files: $(ls "$out" | grep -c '^R-.*\.json$') files"
}

make_analysis_file() {
    local file="$WORK/analysis.bin"
    if [ -s "$file" ]; then
        info "Analysis file: already made"
        return
    fi
    say "Making the analysis file (content-service needs it for the pathway overview; a few minutes)"
    [ -d "$TOOLS/analysis-lib" ] || fail "Run ./slice-viewer.sh setup first."
    # The builder only takes the password as an argument (local database, local machine)
    java "-Xmx$TOOLS_HEAP" -cp "$TOOLS/analysis-lib/*" org.reactome.server.analysis.core.Main \
        -h "bolt://localhost:$NEO4J_BOLT_PORT" -d slice.db -u neo4j -k "$(cat "$PASSWORD_FILE")" -o "$file" \
        > "$LOGS/analysis-file.log" 2>&1 || fail "Making the analysis file failed. See $LOGS/analysis-file.log"
}

start_content_service() {
    say "content-service (http://localhost:$CONTENT_SERVICE_PORT)"
    [ -s "$CONTENT_SERVICE_DIR/target/ContentService.jar" ] || fail "Run ./slice-viewer.sh setup first."
    mkdir -p "$WORK/tmp/tokens" "$WORK/tmp/tuples" "$WORK/tmp/exporter" "$WORK/tmp/empty"
    # Run from the project folder: content-service finds its fonts and pages there. The password goes in an
    # environment variable. MySQL is not needed (mysql.enabled=false): it is only used by the SBML export.
    SPRING_NEO4J_AUTHENTICATION_PASSWORD="$(cat "$PASSWORD_FILE")" start_background content-service "$CONTENT_SERVICE_DIR" \
        java "-Xmx$CONTENT_SERVICE_HEAP" -jar target/ContentService.jar \
        --server.port="$CONTENT_SERVICE_PORT" --server.address=127.0.0.1 \
        --spring.neo4j.uri="bolt://localhost:$NEO4J_BOLT_PORT" --spring.data.neo4j.database=slice.db \
        --spring.neo4j.authentication.username=neo4j \
        --mysql.enabled=false \
        --analysis.data.file="$WORK/analysis.bin" --analysis.token="$WORK/tmp/tokens" \
        --tuples.custom.folder="$WORK/tmp/tuples" \
        --diagram.json.folder="$WORK/diagram-json" --diagram.exporter.temp.folder="$WORK/tmp/exporter" \
        --fireworks.json.folder="$WORK/tmp/empty" --ehld.folder="$WORK/tmp/empty" \
        --svg.summary.file="$WORK/tmp/empty/svgsummary.txt" \
        --spring.mail.host=localhost --spring.mail.port=25 \
        --logging.config="$VIEWER_DIR/logback.xml" --logging.level.org.springframework.data.neo4j.core.mapping=INFO \
        --startup.notification=false --template.server=http://localhost:1 --solr.host=http://localhost:1/solr
    wait_until 300 "content-service" url_ok "http://localhost:$CONTENT_SERVICE_PORT/data/database/version" ||
        fail "content-service did not start. See $LOGS/content-service.log"
}

start_diagram_files_server() {
    say "Diagram files (http://localhost:$DIAGRAM_FILES_PORT)"
    start_background diagram-files "$WORK" python3 -m http.server "$DIAGRAM_FILES_PORT" --bind 127.0.0.1 --directory "$WORK/diagram-json"
    wait_until 30 "diagram file server" url_ok "http://localhost:$DIAGRAM_FILES_PORT/" ||
        fail "The diagram file server did not start. See $LOGS/diagram-files.log"
}

start_website() {
    say "Website (http://localhost:$WEBSITE_PORT; the first start compiles for a few minutes)"
    use_node
    sed "s/__DIAGRAM_FILES_PORT__/$DIAGRAM_FILES_PORT/" "$VIEWER_DIR/proxy.slice-viewer.template.json" > "$WORK/proxy.json"
    start_background website "$WEBSITE_DIR" npx ng serve --configuration curator-local \
        --proxy-config "$WORK/proxy.json" --port "$WEBSITE_PORT" --host 127.0.0.1
    wait_until 900 "website" url_ok "http://localhost:$WEBSITE_PORT/" ||
        fail "The website did not start. See $LOGS/website.log"
}

cmd_start() {
    load_conf
    [ -d "$SLICE_DB_DIR" ] || fail "SLICE_DB_DIR does not exist: $SLICE_DB_DIR"
    [ -d "$SLICE_DIAGRAM_DIR" ] || fail "SLICE_DIAGRAM_DIR does not exist: $SLICE_DIAGRAM_DIR"
    docker info >/dev/null 2>&1 || fail "Docker is not running. Start Docker Desktop, wait until it is running, and try again."
    # Stop a previous run first (it may be for another slice)
    cmd_stop quiet
    for port in "$NEO4J_BOLT_PORT" "$NEO4J_HTTP_PORT" "$CONTENT_SERVICE_PORT" "$DIAGRAM_FILES_PORT" "$WEBSITE_PORT"; do
        port_in_use "$port" && fail "Port $port is already in use by another program (lsof -nP -iTCP:$port). Stop it or change the port in slice-viewer.conf."
    done
    mkdir -p "$WORK" "$LOGS"
    echo "$SLICE_NAME" > "$WORK_DIR/current-slice"
    info "Slice: $SLICE_NAME ($SLICE_DB_DIR)"
    info "Work folder: $WORK"

    start_database
    make_diagram_files
    make_analysis_file
    start_content_service
    start_diagram_files_server
    start_website

    local url="http://localhost:$WEBSITE_PORT/PathwayBrowser/"
    say "Ready: $url"
    info "Stop everything with: ./slice-viewer.sh stop"
    command -v open >/dev/null 2>&1 && open "$url"
}

# ------------------------------------------------------------------------------------------------- stop, status

cmd_stop() {
    load_conf
    [ "${1:-}" = quiet ] || say "Stopping"
    stop_background website
    stop_background diagram-files
    stop_background content-service
    if docker ps -a --format '{{.Names}}' 2>/dev/null | grep -qx "$CONTAINER"; then
        docker stop "$CONTAINER" >/dev/null 2>&1 && info "stopped the Neo4j container"
    fi
}

cmd_status() {
    load_conf
    say "Slice viewer"
    info "Slice: $(cat "$WORK_DIR/current-slice" 2>/dev/null || echo none)"
    info "Neo4j container: $(docker ps --filter "name=^$CONTAINER\$" --format '{{.Status}}' 2>/dev/null | grep . || echo 'not running')"
    local name pid
    for name in content-service diagram-files website; do
        pid="$(cat "$PIDS/$name" 2>/dev/null)"
        if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then info "$name: running"; else info "$name: not running"; fi
    done
    info "Pathway browser: http://localhost:$WEBSITE_PORT/PathwayBrowser/"
}

case "${1:-}" in
    setup)  cmd_setup ;;
    start)  set -m; cmd_start ;;   # set -m: each background program gets its own process group (for stop)
    stop)   cmd_stop ;;
    status) cmd_status ;;
    *)      echo "Usage: $0 setup | start | stop | status"; exit 1 ;;
esac
