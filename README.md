# Pipeline Horizon Jenkins Plugin

[![CI](https://github.com/reder9/pipeline-horizon-jenkins-plugin/actions/workflows/ci.yml/badge.svg)](https://github.com/reder9/pipeline-horizon-jenkins-plugin/actions/workflows/ci.yml)
[![Release](https://github.com/reder9/pipeline-horizon-jenkins-plugin/actions/workflows/release.yml/badge.svg)](https://github.com/reder9/pipeline-horizon-jenkins-plugin/actions/workflows/release.yml)
[![Jenkins Plugin](https://img.shields.io/badge/Jenkins-2.555.3+-007acc.svg?logo=jenkins)](https://plugins.jenkins.io/pipeline-horizon)
[![Strict CSP](https://img.shields.io/badge/Jenkins%20CSP-100%25%20Strict%20Compliant-2ea44f.svg)](#security-performance--strict-csp-architecture)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

**Pipeline Horizon** is a modern, high-performance pipeline DAG visualizer, wall-clock Gantt profiler, full-run log search engine, and build operations control center for Jenkins Pipelines. Built as an enterprise-grade, strict-CSP-compliant successor to Blue Ocean and classic Pipeline Graph View, Horizon handles everything from 3-stage microservice jobs to 200-branch parallel fan-outs, nested `parallel`-in-`parallel` topologies, and 5,000-step loops without pulling developers out of standard Jenkins.

---

## Table of Contents

- [Visual Showcase](#visual-showcase)
- [Why Pipeline Horizon?](#why-pipeline-horizon)
- [Complete Feature Overview](#complete-feature-overview)
- [Keyboard Shortcuts](#keyboard-shortcuts)
- [Installation](#installation)
- [Global Configuration & JCasC](#global-configuration--jcasc)
- [REST API Reference](#rest-api-reference)
- [Security, Performance & Strict CSP Architecture](#security-performance--strict-csp-architecture)
- [Building, Testing & Contributing](#building-testing--contributing)
- [License](#license)

---

## Visual Showcase

### 1. High-Fanout Parallel Heatmap, Nested Parallels & Sub-Stages
When a parallel stage fans out beyond 16 branches, Horizon automatically switches to **Heatmap Mode**: pinning failed, unstable, paused, and slowest branches as rich cards while rendering remaining branches as an instant, filterable grid. Supports arbitrary N-level recursive nesting (`parallel`-in-`parallel` and structured sub-stages) with middle-ellipsis naming so distinguishing suffixes stay readable.

![High-Fanout Parallel Heatmap and Nested Parallel Topologies](docs/images/high_fanout_nested_parallel.png)

### 2. Triage Badges, Downstream Links & Auto-Fit Wrap Flow
Surface critical execution metadata directly on every stage card: `Retried Nx`, `Timed Out`, clickable downstream `build job:` sub-pipeline links, `Longest` critical-path indicators, historical duration delta badges, and `PRE`/`POST` synthetic stage badges with a 1-click **Hide Setup/Post** filter.

![Triage Badges, Downstream Links, and Wrap Flow](docs/images/triage_badges_downstream.png)

### 3. Wall-Clock Timeline (Gantt) Waterfall Mode
Switch between **Wrap Flow**, **Interactive Canvas Flow**, and **Timeline Gantt** in one click. The wall-clock waterfall visualizes true stage start/end offsets, parallel branch overlap, agent wait times, and critical-path bottlenecks at a glance.

![Wall-Clock Timeline Gantt Mode](docs/images/timeline_gantt.png)

### 4. Compare Builds Diff Modal
Diff any build against the **Last Successful**, **Previous**, or any historical run to inspect status shifts, total and per-stage duration regressions, newly failing or fixed JUnit tests, parameter changes, and intervening SCM commits.

![Compare Builds Modal](docs/images/compare_builds.png)

### 5. Global Full-Run Log Search (`Ctrl+Shift+F`)
Stream-search ANSI-stripped logs across every stage and step in a run with case-sensitivity, regex (`.*`), and current-stage scoping. Click any match to deep-link directly to the exact stage, step, and highlighted line.

![Global Full-Run Log Search](docs/images/global_log_search.png)

### 6. Command Palette (`Ctrl+K`)
Jump straight to any stage, nested parallel branch, JUnit test, archived artifact, downstream build, layout engine, or build action from the keyboard.

![Command Palette](docs/images/command_palette.png)

### 7. Declarative Matrix & 22-Stage Serpentine Wrap
Renders Declarative `matrix` stages with axis badges (`[linux] · [chrome]`) and multi-column grids, while auto-fitting single-row layouts down to a readable 70% floor and gracefully wrapping marathon 20+ stage pipelines with smooth serpentine SVG connectors.

![Declarative Matrix Visualization](docs/images/ux_polish_08_matrix.png)

![22-Stage Serpentine Wrap Mode](docs/images/ux_polish_11_wrap.png)

### 8. Zero-Click Failure Triage, Minimized Breadcrumb Strip & Step Terminal
Failed builds automatically surface the root-cause failing step and jump straight to the error log. Collapse the graph into a compact horizontal breadcrumb strip to maximize ANSI TrueColor step terminal height, complete with loop step folding, chunked rendering, per-step search, and line-range deep links (`#stage=...&step=...&L=10-25`).

![Failure Triage and Minimized Graph Strip](docs/images/ux_polish_10_minimized.png)

![Step Terminal and Log Inspector](docs/images/ux_polish_12_drawer.png)

### 9. Classic Jenkins Job Homepage & Job Activity Dashboard
A zero-blocking, cache-first **Pipeline Horizon** preview card hoists cleanly into the top of classic Jenkins job pages above *Last Successful Artifacts* and *Test Result Trend*, paired with a dedicated **Job Activity** view featuring live status filters, rebuild, console shortcuts, and run search.

![Classic Job Homepage Floating Box](docs/images/classic_job_floating_box.png)

![Job Activity Dashboard](docs/images/job_activity_dashboard.png)

---

## Why Pipeline Horizon?

| Capability | Blue Ocean (Deprecated) | Pipeline Graph View | **Pipeline Horizon** |
| :--- | :---: | :---: | :---: |
| **Jenkins Integration** | Fullscreen SPA takeover | Embedded | **Embedded + 1-click Fullscreen, Minimized Strip & Job/Run Preview Cards** |
| **Layout Engines** | Fixed horizontal graph | Fixed graph | **Auto-Fit Wrap Flow, Pan/Zoom Canvas Flow & Wall-Clock Timeline Gantt** |
| **High-Fanout & Nested Topologies** | Flat vertical list | Single-column list | **Recursive N-level `parallel`-in-`parallel`, Matrix Grids & >16-Branch Heatmap** |
| **Full-Run Log Search** | Not built in | Not built in | **`Ctrl+Shift+F` O(1)-Memory Streaming Search (Regex, Case, Deep-Jump)** |
| **Build Comparison** | None | None | **Built-in Compare Builds Diff (Stage Durations, Tests, Params, Commits)** |
| **Keyboard Navigation** | Minimal | Minimal | **`Ctrl+K` Command Palette + Full Keyboard Shortcuts** |
| **Failure Triage & Badges** | Manual click-through | Manual expansion | **Auto-Jump Root-Cause Banner + `Retried`, `Timed Out`, `Downstream`, `POST` Badges** |
| **Loop / Huge Step Stages** | DOM freeze on 1,000+ steps | Heavy DOM | **Automatic Loop Folding & Chunked Virtualized Step Rendering** |
| **System Config & JCasC** | None | Limited | **Manage Jenkins → System + Full JCasC (`unclassified.pipelineHorizon`)** |
| **Jenkins 2.5xx Strict CSP** | Incompatible | Partial | **100% Strict CSP Compliant (0 inline scripts, 0 inline `on*=` handlers)** |
| **Controller Performance** | Heavy REST churn | Moderate | **Bounded LRU Cache, Cold-Cache Request Coalescing & Background Tab Throttling** |

---

## Complete Feature Overview

### 1. Bulletproof Topologies & Scale
- **Recursive N-Level Graph Consolidation**: Accurately models `parallel`-in-`parallel`, sequential stages inside parallel branches, Declarative `matrix` cells, and structured sub-stages.
- **High-Fanout Heatmap Mode (`> 16` Branches)**: Automatically switches large parallel waves to a bounded DOM budget—pinning up to 6 priority/slowest cards while rendering remaining branches in a searchable, status-filterable heatmap grid with a 1-click `Show all` toggle.
- **Smart Naming & Duplicate Trend Disambiguation**: Middle-ellipsis truncation preserves both the action prefix and unique suffix on long generated stage names; historical duration trends disambiguate duplicate stage names using their parent path.
- **Loop Step Folding & Chunked Step Rendering**: Stages with repetitive passing steps automatically fold consecutive passing runs while keeping failures, slowest steps, and deep-linked targets expanded; stages with thousands of steps render in smooth on-demand chunks.

### 2. Three Layout Engines + Minimized Strip
- **Wrap Flow (Default)**: Probes natural graph width, fits cleanly on a single horizontal row whenever scale stays at or above `0.70`, and gracefully wraps into serpentine multi-row connectors only when needed.
- **Canvas Flow**: Infinite pan-and-drag workspace with zoom controls (`-`, `100%`, `+`, `Fit`, `Grid`).
- **Timeline Gantt**: Wall-clock waterfall showing concurrent execution overlap, overhead/queue gaps, and stage durations along a synchronized time axis.
- **Minimized Graph**: Collapses the graph into a single interactive breadcrumb strip so step logs fill the viewport.

### 3. Triage Powertools
- **Global Full-Run Log Search (`Ctrl+Shift+F`)**: Server-side ANSI/console-note-stripped search across all stages or the active stage, with regex support, case toggle, match highlights, surrounding context lines, and 1-click deep-jump.
- **Compare Builds Modal**: Side-by-side diff against `Last Successful`, `Previous`, or any of the last 15 completed builds (status shift, stage duration deltas, newly failed/fixed tests, parameter diffs, and SCM commits).
- **Command Palette (`Ctrl+K`)**: Instant fuzzy search over stages, parallel branches, JUnit tests, artifacts, downstream builds, and UI/build actions.
- **Execution Signal Badges**: Automatic detection and display of `retry` attempt counts, `timeout` markers, clickable downstream `build job:` sub-pipeline cards, skipped `when` reasons, and `PRE`/`POST` synthetic stage tagging with **Hide Setup/Post**.

### 4. Build Operations Control Center
- **Interactive `input` Approval**: Approve or abort paused pipelines with full parameter forms directly in the run view.
- **Jenkinsfile Replay Editor**: Edit and replay pipeline Groovy scripts with line numbers and live `/pipeline-model-converter/validate` syntax checking.
- **Restart from Stage & Stop Build**: CSRF-protected 1-click Declarative stage restarts and live build cancellation.
- **Integrated Explorers**: JUnit Test Explorer (Failed/Skipped/Passed filters + stack traces), Archived Artifacts Browser, Multi-Agent Breakdown Modal, SCM Commit Links (GitHub/GitLab/Bitbucket), and Telemetry JSON/SVG export.

### 5. Classic Jenkins & MultiBranch Integration
- **Job Homepage Floating Box**: Non-blocking, cache-first preview card hoisted full-width above *Last Successful Artifacts* on `/job/{jobName}/`.
- **Build Status Summary Card**: Compact stage progression card on `/job/{jobName}/{buildNumber}/`.
- **Job Activity Dashboard**: Dedicated `/job/{jobName}/horizon/` run history table with status filters, search, rebuild, and console links.
- **MultiBranch Overview**: Dedicated `/job/{multibranch}/horizon/` branch and pull request dashboard with branch/PR tabs and search.

---

## Keyboard Shortcuts

| Shortcut | Action |
| :--- | :--- |
| `Ctrl+K` / `Cmd+K` | Open Command Palette (jump to stages, tests, artifacts, actions) |
| `Ctrl+Shift+F` / `Cmd+Shift+F` | Open Global Full-Run Log Search |
| `Escape` | Close active modal or overlay |
| `↑` / `↓` + `Enter` | Navigate and execute items inside Command Palette |
| `Enter` / `Shift+Enter` | Jump to next / previous match inside stage log search |
| `?` | Open Keyboard Shortcuts help dialog |

---

## Installation

### Option 1: Jenkins Update Center (Recommended)
1. Go to **Manage Jenkins** → **Plugins** → **Available plugins**.
2. Search for **Pipeline Horizon**.
3. Click **Install**.

### Option 2: Direct `.hpi` Upload
Download the latest `pipeline-horizon.hpi` from [GitHub Releases](https://github.com/reder9/pipeline-horizon-jenkins-plugin/releases/latest) and upload it via **Manage Jenkins** → **Plugins** → **Advanced settings** → **Deploy Plugin**.

### Option 3: `jenkins-plugin-cli` / Dockerfile
```dockerfile
RUN jenkins-plugin-cli --plugins \
    workflow-aggregator \
    pipeline-graph-analysis \
    ionicons-api \
    https://github.com/reder9/pipeline-horizon-jenkins-plugin/releases/latest/download/pipeline-horizon.hpi
```

---

## Global Configuration & JCasC

Administrators can configure instance-wide defaults and UI toggles under **Manage Jenkins** → **System** → **Pipeline Horizon**. Individual users can still override visual preferences locally in their browser; global defaults apply whenever a user has not set a personal preference.

![Manage Jenkins System Configuration for Pipeline Horizon](docs/images/global_configuration.png)

### Jenkins Configuration as Code (JCasC)

Pipeline Horizon registers `@Symbol("pipelineHorizon")` under `unclassified`:

```yaml
unclassified:
  pipelineHorizon:
    defaultTheme: "auto"          # "auto" | "dark" | "light"
    defaultLayout: "wrap"         # "wrap" | "scroll" | "timeline"
    defaultDensity: "comfort"     # "comfort" | "compact"
    defaultHideSkipped: false     # Hide conditional/upstream-skipped stages by default
    defaultHideSynthetic: false   # Hide passing Declarative Checkout/Tool/Post stages by default
    showJobFloatingBox: true      # Show compact preview card on classic Pipeline job homepages
    showRunSummaryCard: true      # Show compact preview card on classic Jenkins build status pages
    maxCacheEntries: 256          # Bounded LRU cache capacity for completed run graphs (16–2048)
```

### Configuration Parameter Reference

| JCasC Key | Type | Allowed Values | Default | Description |
| :--- | :--- | :--- | :---: | :--- |
| `defaultTheme` | `string` | `auto`, `dark`, `light` | `auto` | Default color theme (follows Jenkins theme/OS when `auto`). |
| `defaultLayout` | `string` | `wrap`, `scroll`, `timeline` | `wrap` | Default execution graph layout (`Wrap Flow`, `Canvas Flow`, or `Timeline Gantt`). |
| `defaultDensity` | `string` | `comfort`, `compact` | `comfort` | Default stage card density (`Expanded` vs `Compact`). |
| `defaultHideSkipped` | `boolean` | `true`, `false` | `false` | Hides conditional/upstream-skipped stages for first-time viewers. |
| `defaultHideSynthetic` | `boolean` | `true`, `false` | `false` | Hides passing Declarative `PRE`/`POST` synthetic stages (failing ones always stay visible). |
| `showJobFloatingBox` | `boolean` | `true`, `false` | `true` | Enables or disables the floating preview card on classic Pipeline job homepages. |
| `showRunSummaryCard` | `boolean` | `true`, `false` | `true` | Enables or disables the summary preview card on classic build overview pages. |
| `maxCacheEntries` | `integer` | `16` – `2048` | `256` | Maximum number of completed build graph models kept in the controller LRU cache. |

---

## REST API Reference

All endpoints enforce Jenkins RBAC (`Item.READ` for reads; `Item.BUILD` / `Item.CANCEL` + `@RequirePOST` + CSRF crumb for mutations) and emit `Server-Timing: horizon;dur=<ms>` telemetry headers:

| Endpoint | Method | Purpose |
| :--- | :---: | :--- |
| `.../job/{job}/horizon/apiLastRunPreview` | `GET` | Lightweight, coalesced latest-run preview payload for job homepage hydration |
| `.../{build}/horizon/apiRunPreview` | `GET` | Lightweight run preview payload for classic build summary hydration |
| `.../{build}/horizon/apiGraph?view=canvas` | `GET` | Core DAG graph, stages, steps, badges, and timing model (defers heavy detail tabs) |
| `.../{build}/horizon/apiDetails?section={artifacts\|tests\|replay\|changes}` | `GET` | On-demand deferred tab payload for artifacts, JUnit tests, replay script, or SCM changes |
| `.../{build}/horizon/apiStepLog?nodeId={id}&start={offset}` | `GET` | Incremental tail-safe step log streaming |
| `.../{build}/horizon/apiSearchLogs?q={query}&regex={bool}&caseSensitive={bool}&stageId={id}` | `GET` | `O(1)`-memory streaming full-run log search with byte and match caps |
| `.../{build}/horizon/apiCompare?baseBuild={lastSuccessful\|previous\|number}` | `GET` | Lightweight `AnalysisScope.COMPARE` diff against a baseline build |
| `.../{build}/horizon/apiInputSubmit` | `POST` | Approve or abort pending Jenkins `input` steps |
| `.../{build}/horizon/apiRestartStage` | `POST` | Restart a Declarative Pipeline from a specific stage |
| `.../{build}/horizon/apiReplay` | `POST` | Replay a build with edited Groovy script(s) |
| `.../{build}/horizon/apiStopBuild` | `POST` | Cancel an in-progress run |

---

## Security, Performance & Strict CSP Architecture

1. **100% Jenkins 2.5xx Strict CSP Compliance**:
   - Zero inline `<script>` blocks and zero inline `on*=` attributes across every `.jelly` view and `.js` asset in the entire plugin—enforced continuously by automated regression tests.
   - All frontend scripts and styles are served as modular static resources under `${resURL}/plugin/pipeline-horizon/` with standard browser caching.
2. **Scoped Analysis & Sub-Millisecond LRU Caching**:
   - Completed runs are immutable and cached in a configurable, thread-safe LRU cache (`maxCacheEntries`, default 256).
   - Dedicated `AnalysisScope` tiers (`PREVIEW`, `CANVAS`, `COMPARE`, `FULL`) avoid loading replay scripts, artifact trees, or historical trend scans unless requested.
   - `IN_FLIGHT_PREVIEWS` coalesces concurrent cold-cache requests on high-traffic job homepages so a burst of browsers never stampedes the controller.
3. **`O(1)`-Memory Streaming Log Search & Tail-Safe Buffering**:
   - `doApiSearchLogs` streams logs line-by-line via `LineScanningOutputStream` with bounded per-step and total byte caps, avoiding multi-megabyte heap allocations.
   - Step log previews cap in-memory buffers at `512 KB` with direct links to full raw console output.
4. **Page Visibility Auto-Throttling**:
   - Hidden browser tabs automatically pause live polling and resume immediately on tab focus.
5. **Automated Scale Benchmarks (Verified on Every Build)**:
   - Backend Java/JenkinsRule suite (`PipelinePerformanceAndScaleTest`): 40-branch parallel cold-cache 8-thread concurrency stampede, 30-stage marathon latency check, and 2.2 MB streaming log scanner benchmark (~27 ms).
   - Frontend Node benchmark suite (`test/performance-scale.test.mjs`): 200-branch heatmap partitioning (~1 ms), 5,000-step loop folding & chunking (~2.5 ms), 100-stage / 50-parallel Gantt computation (~1 ms), and 500-item Command Palette indexing & fuzzy search (~2 ms).

---

## Building, Testing & Contributing

Requirements: **Java 21+**, **Maven 3.9+**, and **Node.js 20+** (for frontend unit & scale benchmark suites).

```bash
# Run frontend layout, scale benchmark, and strict-CSP/emoji audit tests (57 tests)
npm test

# Run full Java unit tests, JenkinsRule integration/scale tests, Node suites, HPI packaging & SpotBugs (95 tests)
mvn clean verify

# Package plugin HPI quickly without running tests
mvn clean package -DskipTests

# Launch a local interactive Jenkins instance with Pipeline Horizon installed
mvn hpi:run
```

See [CONTRIBUTING.md](CONTRIBUTING.md) for pull request and development guidelines.

---

## License

Licensed under the [MIT License](LICENSE).
