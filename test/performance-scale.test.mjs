import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { performance } from 'node:perf_hooks';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const SRC_MAIN = path.resolve(__dirname, '../src/main');
const JS_PATH = path.resolve(SRC_MAIN, 'webapp/js/horizon-run.js');
const jsContent = fs.readFileSync(JS_PATH, 'utf8');

function extractFunctionSource(source, fnName) {
    const marker = `function ${fnName}(`;
    const start = source.indexOf(marker);
    assert.notEqual(start, -1, `Expected to find ${marker} in horizon-run.js`);
    let braceIdx = source.indexOf('{', start);
    let depth = 0;
    let inSingle = false;
    let inDouble = false;
    let inLineComment = false;
    let inBlockComment = false;

    for (let i = braceIdx; i < source.length; i++) {
        const ch = source[i];
        const next = source[i + 1];
        if (inLineComment) { if (ch === '\n') inLineComment = false; continue; }
        if (inBlockComment) { if (ch === '*' && next === '/') { inBlockComment = false; i++; } continue; }
        if (inSingle) { if (ch === '\\') { i++; continue; } if (ch === '\'') inSingle = false; continue; }
        if (inDouble) { if (ch === '\\') { i++; continue; } if (ch === '"') inDouble = false; continue; }
        if (ch === '/' && next === '/') { inLineComment = true; i++; continue; }
        if (ch === '/' && next === '*') { inBlockComment = true; i++; continue; }
        if (ch === '\'') { inSingle = true; continue; }
        if (ch === '"') { inDouble = true; continue; }
        if (ch === '{') depth++;
        else if (ch === '}') {
            depth--;
            if (depth === 0) return source.slice(start, i + 1);
        }
    }
    throw new Error(`Could not find closing brace for ${fnName}`);
}

function loadScaleFunctions() {
    const fnNames = [
        'getStagePriorityRank',
        'partitionHighFanoutBranches',
        'isStageAttentionStatus',
        'shouldHideStageByFilters',
        'isFoldablePassingStep',
        'buildStepDisplayPlan',
        'computeInitialChunkLimit',
        'buildTimelineModel',
        'buildCommandPaletteItems',
        'scoreCommandPaletteMatch',
        'filterCommandPaletteItems'
    ];
    const prelude = `
        var HIGH_FANOUT_THRESHOLD = 16;
        var HIGH_FANOUT_MAX_PINNED = 6;
        var STEP_FOLD_STAGE_MIN_STEPS = 25;
        var STEP_FOLD_MIN_RUN = 6;
        var STEP_RENDER_CHUNK_SIZE = 150;
        var expandedFoldedStepGroups = {};
        function formatDuration(ms) { return ms >= 1000 ? (ms / 1000).toFixed(1) + 's' : (ms + 'ms'); }
        function isStepGroup(step) { return !!(step && step.block && step.childStepsCount > 0); }
    `;
    const body = fnNames.map((n) => extractFunctionSource(jsContent, n)).join('\n\n');
    const exportsTail = `\n({ ${fnNames.join(', ')} });`;
    const ctx = vm.createContext({});
    return vm.runInContext(prelude + '\n' + body + exportsTail, ctx);
}

function walkFiles(dir, exts, out = []) {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
        const full = path.join(dir, entry.name);
        if (entry.isDirectory()) {
            walkFiles(full, exts, out);
        } else if (exts.some((ext) => full.endsWith(ext))) {
            out.push(full);
        }
    }
    return out;
}

const api = loadScaleFunctions();
const BUDGET_MULTIPLIER = process.env.CI ? 5 : 1;

// Warm up V8 JIT inside the vm context before measuring steady-state algorithmic budgets
(function warmupScaleFunctions() {
    const sampleBranches = Array.from({ length: 24 }, (_, i) => ({
        id: `wb-${i}`,
        name: `Warmup Branch ${i}`,
        status: i === 0 ? 'FAILED' : 'SUCCESS',
        durationMillis: 100 + i,
        agent: 'agent-0'
    }));
    api.partitionHighFanoutBranches(sampleBranches, {});

    const sampleSteps = Array.from({ length: 60 }, (_, i) => ({
        id: `ws-${i}`,
        name: 'echo',
        displayName: `Warmup step ${i}`,
        status: i === 30 ? 'FAILED' : 'SUCCESS',
        durationMillis: 10
    }));
    const warmPlan = api.buildStepDisplayPlan(sampleSteps, { subStages: [] }, {}, {});
    api.computeInitialChunkLimit(warmPlan.entries, {});

    const t0 = 1_700_000_000_000;
    api.buildTimelineModel([
        { id: 'w-1', name: 'Warmup', status: 'SUCCESS', startTimeMillis: t0, durationMillis: 500, agentAllocationMillis: 50 }
    ], t0, 1000, false, false);

    const warmItems = api.buildCommandPaletteItems({
        stages: [{ id: 'w-1', name: 'Warmup Stage', status: 'SUCCESS', durationMillis: 100 }],
        artifacts: [],
        testCases: []
    });
    api.filterCommandPaletteItems(warmItems, 'Warmup', 10);
})();

describe('Phase 4 — Frontend Scale Benchmarks & Full-Plugin Strict CSP Audit', () => {
    describe('1. Algorithmic Scale & DOM-Budget Benchmarks', () => {
        it('should partition 200 parallel branches into heatmap mode in < 50ms with bounded pinned cards', () => {
            const branches = [];
            for (let i = 1; i <= 200; i++) {
                branches.push({
                    id: `b-${i}`,
                    name: `Matrix Shard ${i} - linux-amd64`,
                    status: i % 17 === 0 ? 'FAILED' : 'SUCCESS',
                    durationMillis: 500 + (i * 37) % 12000,
                    agent: `agent-${i % 10}`
                });
            }
            const t0 = performance.now();
            const part = api.partitionHighFanoutBranches(branches, {});
            const elapsedMs = performance.now() - t0;
            const budgetMs = 50 * BUDGET_MULTIPLIER;

            assert.equal(part.isHeatmapMode, true);
            assert.equal(part.pinned.length, 6, 'Pinned cards must be strictly bounded to 6');
            assert.equal(part.tiles.length, 194);
            assert.ok(elapsedMs < budgetMs, `200-branch heatmap partitioning took ${elapsedMs.toFixed(2)}ms (budget ${budgetMs}ms)`);
        });

        it('should fold & chunk a 5,000-step stage in < 100ms while preserving all failing steps', () => {
            const steps = [];
            for (let i = 1; i <= 5000; i++) {
                steps.push({
                    id: `st-${i}`,
                    name: 'echo',
                    displayName: `Loop step ${i}`,
                    status: (i === 400 || i === 2500 || i === 4800) ? 'FAILED' : 'SUCCESS',
                    durationMillis: 15
                });
            }
            const t0 = performance.now();
            const plan = api.buildStepDisplayPlan(steps, { subStages: [] }, {}, {});
            const initLimit = api.computeInitialChunkLimit(plan.entries, {});
            const elapsedMs = performance.now() - t0;
            const budgetMs = 100 * BUDGET_MULTIPLIER;

            assert.ok(plan.foldedGroupsCount >= 4, 'Should fold consecutive passing runs between failures');
            assert.ok(plan.entries.length < 25, `5,000 passing steps with 3 failures should collapse to < 25 DOM entries, got ${plan.entries.length}`);
            assert.ok(initLimit <= 150, `Initial chunk limit must stay bounded (<= 150), got ${initLimit}`);
            assert.ok(elapsedMs < budgetMs, `5,000-step plan took ${elapsedMs.toFixed(2)}ms (budget ${budgetMs}ms)`);
        });

        it('should compute a 100-stage / 50-parallel-branch Timeline Gantt model in < 50ms', () => {
            const t0Ms = 1_700_000_000_000;
            const stages = [];
            for (let i = 1; i <= 50; i++) {
                stages.push({
                    id: `seq-${i}`,
                    name: `Sequential Stage ${i}`,
                    status: 'SUCCESS',
                    startTimeMillis: t0Ms + (i - 1) * 1000,
                    durationMillis: 900,
                    agentAllocationMillis: i % 5 === 0 ? 200 : 0
                });
            }
            const parKids = [];
            for (let j = 1; j <= 50; j++) {
                parKids.push({
                    id: `par-${j}`,
                    name: `Parallel Shard ${j}`,
                    status: j === 25 ? 'UNSTABLE' : 'SUCCESS',
                    startTimeMillis: t0Ms + 50000,
                    durationMillis: 2000 + j * 100,
                    agentAllocationMillis: 500
                });
            }
            stages.push({
                id: 'par-root',
                name: '50-Way Fanout',
                status: 'UNSTABLE',
                startTimeMillis: t0Ms + 50000,
                durationMillis: 7000,
                children: parKids
            });

            const t0 = performance.now();
            const model = api.buildTimelineModel(stages, t0Ms, 57000, false, false);
            const elapsedMs = performance.now() - t0;
            const budgetMs = 50 * BUDGET_MULTIPLIER;

            assert.equal(model.rows.length, 101, '50 sequential + 1 group + 50 parallel branches');
            assert.equal(model.ticks.length, 5);
            for (const row of model.rows) {
                assert.ok(row.leftPct >= 0 && row.leftPct <= 100, `Row leftPct out of bounds: ${row.leftPct}`);
                assert.ok(row.widthPct > 0 && row.leftPct + row.widthPct <= 100.1, `Row bar overflows 100%`);
            }
            assert.ok(elapsedMs < budgetMs, `100-stage timeline build took ${elapsedMs.toFixed(2)}ms (budget ${budgetMs}ms)`);
        });

        it('should build & fuzzy-filter 500 Command Palette items in < 50ms', () => {
            const stages = [];
            for (let i = 1; i <= 450; i++) {
                stages.push({ id: `s-${i}`, name: `Microservice Deploy Region-${i % 12} Service-${i}`, status: 'SUCCESS', durationMillis: 300 });
            }
            const artifacts = [];
            for (let a = 1; a <= 50; a++) {
                artifacts.push({ name: `report-${a}.json`, relativePath: `reports/report-${a}.json` });
            }
            const t0 = performance.now();
            const items = api.buildCommandPaletteItems({ stages, artifacts, testCases: [] });
            const matches = api.filterCommandPaletteItems(items, 'Service-420', 30);
            const elapsedMs = performance.now() - t0;
            const budgetMs = 50 * BUDGET_MULTIPLIER;

            assert.ok(items.length >= 490);
            assert.equal(matches[0].stageId, 's-420');
            assert.ok(matches.length <= 30);
            assert.ok(elapsedMs < budgetMs, `500-item Command Palette search took ${elapsedMs.toFixed(2)}ms (budget ${budgetMs}ms)`);
        });
    });

    describe('2. Full-Plugin Strict Jenkins 2.5xx CSP & Zero-Emoji Guardrails', () => {
        it('should have ZERO inline <script> tags in EVERY .jelly file across the entire plugin', () => {
            const jellyFiles = walkFiles(SRC_MAIN, ['.jelly']);
            assert.ok(jellyFiles.length >= 6, 'Expected to audit all plugin Jelly views');
            const violations = [];
            for (const f of jellyFiles) {
                const txt = fs.readFileSync(f, 'utf8');
                const tags = (txt.match(/<script(?:\s[^>]*)?>/gi) || []).filter((t) => !/\bsrc=/i.test(t));
                if (tags.length > 0) {
                    violations.push(`${path.relative(SRC_MAIN, f)} (${tags.length} inline <script>)`);
                }
            }
            assert.deepEqual(violations, [], `Found inline <script> tags: ${violations.join(', ')}`);
        });

        it('should have ZERO inline on*= event handlers in EVERY .jelly and .js file across the entire plugin', () => {
            const files = walkFiles(SRC_MAIN, ['.jelly', '.js']);
            assert.ok(files.length >= 10);
            const violations = [];
            for (const f of files) {
                const txt = fs.readFileSync(f, 'utf8');
                const handlers = txt.match(/\bon(?:click|change|input|keydown|keyup|submit|mouseover|mouseout)=/gi) || [];
                if (handlers.length > 0) {
                    violations.push(`${path.relative(SRC_MAIN, f)} (${handlers.length} inline handlers)`);
                }
            }
            assert.deepEqual(violations, [], `Found inline on*= handlers: ${violations.join(', ')}`);
        });

        it('should contain ZERO raw emojis across EVERY .jelly, .js, and .css file in src/main', () => {
            const files = walkFiles(SRC_MAIN, ['.jelly', '.js', '.css']);
            const emojiRe = /\p{Extended_Pictographic}/gu;
            const violations = [];
            for (const f of files) {
                const txt = fs.readFileSync(f, 'utf8');
                const found = txt.match(emojiRe) || [];
                if (found.length > 0) {
                    violations.push(`${path.relative(SRC_MAIN, f)}: ${found.join(' ')}`);
                }
            }
            assert.deepEqual(violations, [], `Found raw emojis: ${violations.join('; ')}`);
        });
    });
});
