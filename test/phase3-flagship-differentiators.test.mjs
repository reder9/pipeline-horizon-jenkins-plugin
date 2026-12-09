import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const JS_PATH = path.resolve(__dirname, '../src/main/webapp/js/horizon-run.js');
const CSS_PATH = path.resolve(__dirname, '../src/main/webapp/css/horizon-run.css');
const JELLY_PATH = path.resolve(__dirname, '../src/main/resources/io/jenkins/plugins/horizon/HorizonRunAction/index.jelly');
const GLOBAL_CONFIG_JELLY_PATH = path.resolve(__dirname, '../src/main/resources/io/jenkins/plugins/horizon/HorizonGlobalConfiguration/config.jelly');

const jsContent = fs.readFileSync(JS_PATH, 'utf8');
const cssContent = fs.readFileSync(CSS_PATH, 'utf8');
const jellyContent = fs.readFileSync(JELLY_PATH, 'utf8');
const globalConfigJelly = fs.readFileSync(GLOBAL_CONFIG_JELLY_PATH, 'utf8');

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

        if (inLineComment) {
            if (ch === '\n') inLineComment = false;
            continue;
        }
        if (inBlockComment) {
            if (ch === '*' && next === '/') {
                inBlockComment = false;
                i++;
            }
            continue;
        }
        if (inSingle) {
            if (ch === '\\') { i++; continue; }
            if (ch === '\'') inSingle = false;
            continue;
        }
        if (inDouble) {
            if (ch === '\\') { i++; continue; }
            if (ch === '"') inDouble = false;
            continue;
        }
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

function loadPhase3Functions() {
    const fnNames = [
        'isStageAttentionStatus',
        'shouldHideStageByFilters',
        'formatDurationDelta',
        'buildTimelineModel',
        'buildCommandPaletteItems',
        'scoreCommandPaletteMatch',
        'filterCommandPaletteItems'
    ];
    const prelude = `
        function formatDuration(ms) { return ms >= 1000 ? (ms / 1000).toFixed(1) + 's' : (ms + 'ms'); }
    `;
    const body = fnNames.map((n) => extractFunctionSource(jsContent, n)).join('\n\n');
    const exportsTail = `\n({ ${fnNames.join(', ')} });`;
    const ctx = vm.createContext({});
    return vm.runInContext(prelude + '\n' + body + exportsTail, ctx);
}

const api = loadPhase3Functions();

describe('Phase 3 — Flagship Differentiators Regression Tests', () => {
    describe('1. Waterfall / Gantt Timeline Model', () => {
        it('should plot sequential stages, overlapping parallel branches, and agent queue wait bars on a shared wall-clock axis', () => {
            const t0 = 1_700_000_000_000;
            const stages = [
                { id: '1', name: 'Checkout', status: 'SUCCESS', startTimeMillis: t0, durationMillis: 2000, syntheticType: 'PRE' },
                {
                    id: '2',
                    name: 'Parallel Tests',
                    status: 'SUCCESS',
                    startTimeMillis: t0 + 2000,
                    durationMillis: 8000,
                    children: [
                        { id: '3', name: 'Unit', status: 'SUCCESS', startTimeMillis: t0 + 2000, durationMillis: 4000, agentAllocationMillis: 1000 },
                        { id: '4', name: 'E2E', status: 'FAILED', startTimeMillis: t0 + 4000, durationMillis: 6000, agentAllocationMillis: 2000 }
                    ]
                }
            ];

            const model = api.buildTimelineModel(stages, t0, 10000, false, false);
            assert.equal(model.spanMs, 10000);
            assert.equal(model.ticks.length, 5);
            assert.equal(model.ticks[0].pct, 0);
            assert.equal(model.ticks[4].pct, 100);
            assert.equal(model.rows.length, 4, 'Checkout + Parallel group + 2 branches');

            const checkout = model.rows[0];
            assert.equal(checkout.leftPct, 0);
            assert.equal(checkout.widthPct, 20);

            const parGroup = model.rows[1];
            assert.equal(parGroup.isGroup, true);
            assert.equal(parGroup.branchCount, 2);

            const e2e = model.rows[3];
            assert.equal(e2e.depth, 1);
            assert.equal(e2e.leftPct, 40);
            assert.equal(e2e.widthPct, 60);
            assert.equal(e2e.waitLeftPct, 20, '2s agent queue wait before t+4s starts at 20%');
            assert.equal(e2e.waitWidthPct, 20);
        });

        it('should respect hideSynthetic filter on timeline rows while preserving failing stages', () => {
            const t0 = 1_700_000_000_000;
            const stages = [
                { id: '1', name: 'Declarative: Checkout SCM', status: 'SUCCESS', syntheticType: 'PRE', startTimeMillis: t0, durationMillis: 500 },
                { id: '2', name: 'Build', status: 'SUCCESS', startTimeMillis: t0 + 500, durationMillis: 2000 },
                { id: '3', name: 'Declarative: Post Actions', status: 'FAILED', syntheticType: 'POST', startTimeMillis: t0 + 2500, durationMillis: 500 }
            ];
            const model = api.buildTimelineModel(stages, t0, 3000, false, true);
            const names = Array.from(model.rows, (r) => r.name);
            assert.deepEqual(names, ['Build', 'Declarative: Post Actions']);
        });
    });

    describe('2. Run-to-Run Duration Delta Formatting', () => {
        it('should format positive regressions, negative improvements, and zero deltas clearly', () => {
            assert.equal(api.formatDurationDelta(2500, 50), '+2.5s (+50%)');
            assert.equal(api.formatDurationDelta(-1200, -24.4), '-1.2s (-24%)');
            assert.equal(api.formatDurationDelta(0, 0), '0ms');
        });
    });

    describe('3. Command Palette (Ctrl+K) Indexing & Fuzzy Ranking', () => {
        const sampleGraph = {
            previousBuildNumber: 41,
            nextBuildNumber: 43,
            stages: [
                { id: '10', name: 'Flaky Retry Stage', status: 'SUCCESS', durationMillis: 250, retryCount: 1 },
                {
                    id: '20',
                    name: 'Parallel Matrix',
                    status: 'FAILED',
                    children: [
                        { id: '21', name: 'Integration Linux', status: 'FAILED', durationMillis: 5200, timedOut: true }
                    ]
                }
            ],
            testCases: [
                { name: 'testCheckoutFlow', className: 'com.acme.CheckoutSpec', status: 'FAILED' },
                { name: 'testPassingCase', className: 'com.acme.PassSpec', status: 'PASSED' }
            ],
            artifacts: [
                { name: 'bundle.tar.gz', relativePath: 'dist/bundle.tar.gz' }
            ]
        };

        it('should index stages, nested branches, failed tests, artifacts, and quick actions', () => {
            const items = api.buildCommandPaletteItems(sampleGraph);
            const cats = new Set(Array.from(items, (i) => i.category));
            assert.ok(cats.has('Stages'));
            assert.ok(cats.has('Failed Tests'));
            assert.ok(cats.has('Artifacts'));
            assert.ok(cats.has('Actions'));
            assert.ok(items.some((i) => i.stageId === '21'), 'Nested parallel branch must be indexed');
            assert.ok(!items.some((i) => i.title === 'testPassingCase'), 'Passing tests should not clutter Failed Tests section');
        });

        it('should rank exact/prefix/fuzzy subsequence queries accurately', () => {
            const items = api.buildCommandPaletteItems(sampleGraph);
            const ganttMatches = api.filterCommandPaletteItems(items, 'gantt', 5);
            assert.equal(ganttMatches[0].action, 'layout-timeline');

            const fuzzyStage = api.filterCommandPaletteItems(items, 'flk', 5);
            assert.equal(fuzzyStage[0].stageId, '10');

            const testMatch = api.filterCommandPaletteItems(items, 'CheckoutFlow', 5);
            assert.equal(testMatch[0].kind, 'test');
        });
    });

    describe('4. Phase 3 CSS, GlobalConfiguration Jelly & Strict CSP Guardrails', () => {
        it('should define light and dark styles for Timeline Gantt, Compare modal, and Command Palette', () => {
            for (const selector of [
                '.timeline-gantt-root',
                '.timeline-wait-bar',
                '.timeline-exec-bar',
                '.cmp-modal-dialog',
                '.cmp-stage-row',
                '.cmdp-dialog',
                '.cmdp-item',
                '.horizon-container.theme-dark .timeline-header-row',
                '.horizon-container.theme-dark .cmp-modal-dialog',
                '.horizon-container.theme-dark .cmdp-dialog'
            ]) {
                assert.ok(cssContent.includes(selector), `Expected CSS selector ${selector} in horizon-run.css`);
            }
        });

        it('should configure GlobalConfiguration cleanly without redundant checkMethod or inline handlers', () => {
            assert.ok(globalConfigJelly.includes('title="Pipeline Horizon"'));
            assert.ok(globalConfigJelly.includes('field="maxCacheEntries"'));
            assert.ok(!globalConfigJelly.includes('checkMethod="post"'));
            const inlineHandlers = jellyContent.match(/\bon(?:click|change|input|keydown|keyup|submit)=/gi) || [];
            assert.equal(inlineHandlers.length, 0);
            const emojiRegex = /\p{Extended_Pictographic}/gu;
            assert.equal((globalConfigJelly.match(emojiRegex) || []).length, 0);
        });
    });
});
