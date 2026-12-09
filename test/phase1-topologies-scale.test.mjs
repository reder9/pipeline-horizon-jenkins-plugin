import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const pluginRoot = path.resolve(__dirname, '..');
const jsPath = path.join(pluginRoot, 'src', 'main', 'webapp', 'js', 'horizon-run.js');
const cssPath = path.join(pluginRoot, 'src', 'main', 'webapp', 'css', 'horizon-run.css');

const jsCode = fs.readFileSync(jsPath, 'utf8');
const cssCode = fs.readFileSync(cssPath, 'utf8');

function extractFunctionSource(code, funcName) {
    const sig = `function ${funcName}(`;
    const start = code.indexOf(sig);
    assert.ok(start !== -1, `Function ${funcName} must exist in horizon-run.js`);
    let braceIdx = code.indexOf('{', start);
    let depth = 0;
    let inSingle = false;
    let inDouble = false;
    let escaped = false;
    for (let i = braceIdx; i < code.length; i++) {
        const ch = code[i];
        if (escaped) {
            escaped = false;
            continue;
        }
        if (ch === '\\' && (inSingle || inDouble)) {
            escaped = true;
            continue;
        }
        if (!inDouble && ch === "'") {
            inSingle = !inSingle;
            continue;
        }
        if (!inSingle && ch === '"') {
            inDouble = !inDouble;
            continue;
        }
        if (inSingle || inDouble) continue;
        if (ch === '{') depth++;
        else if (ch === '}') {
            depth--;
            if (depth === 0) {
                return code.slice(start, i + 1);
            }
        }
    }
    throw new Error(`Could not find closing brace for ${funcName}`);
}

function loadPhase1Functions() {
    const fns = [
        'middleEllipsis',
        'getFirstSelectableLeafStage',
        'getStagePriorityRank',
        'isAttentionStageStatus',
        'isRunningStageStatus',
        'partitionHighFanoutBranches',
        'getAllStagesFlat',
        'findStage',
        'findStageAndParent',
        'isStepGroup',
        'isFoldablePassingStep',
        'buildStepDisplayPlan',
        'computeInitialChunkLimit'
    ];
    const preamble = `
        var HIGH_FANOUT_THRESHOLD = 16;
        var HIGH_FANOUT_MAX_PINNED = 6;
        var STEP_FOLD_STAGE_MIN_STEPS = 25;
        var STEP_FOLD_MIN_RUN = 6;
        var STEP_RENDER_CHUNK_SIZE = 150;
        var expandedFoldedStepGroups = {};
    `;
    const script = preamble + '\n' + fns.map((name) => extractFunctionSource(jsCode, name)).join('\n');
    const ctx = vm.createContext({});
    vm.runInContext(script, ctx);
    return ctx;
}

const api = loadPhase1Functions();

describe('Phase 1 — Bulletproof Topologies & Scale Frontend Tests', () => {
    describe('1. Middle-Ellipsis Stage Naming', () => {
        it('should preserve short names untouched', () => {
            assert.equal(api.middleEllipsis('Checkout', 34), 'Checkout');
            assert.equal(api.middleEllipsis('Deploy Prod', 11), 'Deploy Prod');
            assert.equal(api.middleEllipsis('', 20), '');
            assert.equal(api.middleEllipsis(null, 20), '');
        });

        it('should preserve both prefix action and suffix distinguisher on long generated stage names', () => {
            const nameA = 'Deploy microservice-auth-api to us-east-1 (v2.14.0-rc4)';
            const nameB = 'Deploy microservice-auth-api to eu-west-1 (v2.14.0-rc5)';
            const resA = api.middleEllipsis(nameA, 34);
            const resB = api.middleEllipsis(nameB, 34);

            assert.ok(resA.includes('\u2026'), 'Truncated name must contain ellipsis');
            assert.ok(resA.length <= 34, `Expected <= 34 chars, got ${resA.length}: ${resA}`);
            assert.ok(resA.startsWith('Deploy micro'), 'Prefix should be preserved');
            assert.ok(resA.endsWith('v2.14.0-rc4)'), 'Suffix version/env should be preserved');
            assert.notEqual(resA, resB, 'Names differing only at the suffix must remain distinguishable');
        });
    });

    describe('2. Recursive Nested Parallel Stage Lookups', () => {
        const tree = [
            { id: '1', name: 'Build', status: 'SUCCESS', children: [] },
            {
                id: '2',
                name: 'All Services',
                status: 'FAILED',
                children: [
                    {
                        id: '3',
                        name: 'Service A',
                        status: 'FAILED',
                        children: [
                            { id: '4', name: 'Unit A', status: 'SUCCESS', children: [] },
                            { id: '5', name: 'Lint A', status: 'FAILED', children: [] }
                        ]
                    },
                    { id: '6', name: 'Service B', status: 'SUCCESS', children: [] }
                ]
            }
        ];

        it('should find deeply nested parallel stages recursively', () => {
            assert.equal(api.findStage(tree, '5')?.name, 'Lint A');
            assert.equal(api.findStage(tree, '4')?.name, 'Unit A');
            assert.equal(api.findStage(tree, 'missing'), null);
        });

        it('should return immediate parent for deeply nested parallel stages', () => {
            const info = api.findStageAndParent(tree, '5');
            assert.equal(info.stage?.name, 'Lint A');
            assert.equal(info.parent?.name, 'Service A');
        });

        it('should flatten all nested parallel stages in getAllStagesFlat', () => {
            const flat = api.getAllStagesFlat(tree);
            assert.deepEqual(Array.from(flat, (s) => s.id), ['1', '2', '3', '4', '5', '6']);
        });

        it('should resolve the first selectable leaf inside nested parallel stages', () => {
            const leaf = api.getFirstSelectableLeafStage(tree[1]);
            assert.equal(leaf?.id, '4');
            assert.equal(leaf?.name, 'Unit A');
        });
    });

    describe('3. High-Fanout Parallel Heatmap Partitioning (> 16 branches)', () => {
        function makeBranches(count) {
            const arr = [];
            for (let i = 1; i <= count; i++) {
                arr.push({
                    id: `b-${i}`,
                    name: `Test Shard #${i}`,
                    status: 'SUCCESS',
                    durationMillis: 1000 + i * 50,
                    agent: `worker-${i % 4}`
                });
            }
            return arr;
        }

        it('should stay in full-card mode for <= 16 branches', () => {
            const part = api.partitionHighFanoutBranches(makeBranches(16), {});
            assert.equal(part.isHighFanout, false);
            assert.equal(part.isHeatmapMode, false);
            assert.equal(part.pinned.length, 16);
            assert.equal(part.tiles.length, 0);
        });

        it('should switch to heatmap mode for > 16 branches and pin priority + slowest branches', () => {
            const branches = makeBranches(24);
            branches[10].status = 'FAILED';
            branches[15].status = 'UNSTABLE';
            branches[19].status = 'IN_PROGRESS';
            branches[22].durationMillis = 45000; // slowest passing branch

            const part = api.partitionHighFanoutBranches(branches, {});
            assert.equal(part.isHighFanout, true);
            assert.equal(part.isHeatmapMode, true);
            assert.equal(part.pinned.length, 4, 'Should pin FAILED, UNSTABLE, IN_PROGRESS, and slowest branch');
            assert.deepEqual(Array.from(part.pinned, (b) => b.id), ['b-11', 'b-16', 'b-20', 'b-23']);
            assert.equal(part.tiles.length, 20);
        });

        it('should cap pinned cards at HIGH_FANOUT_MAX_PINNED (6) even when many branches fail', () => {
            const branches = makeBranches(30);
            for (let i = 0; i < 12; i++) branches[i].status = 'FAILED';

            const part = api.partitionHighFanoutBranches(branches, {});
            assert.equal(part.pinned.length, 6);
            assert.equal(part.tiles.length, 24);
        });

        it('should filter by search query and statusFilter and support expandedAll toggle', () => {
            const branches = makeBranches(22);
            branches[3].status = 'FAILED';
            branches[8].status = 'IN_PROGRESS';

            const attentionOnly = api.partitionHighFanoutBranches(branches, { statusFilter: 'attention' });
            assert.equal(attentionOnly.filteredCount, 1);
            assert.equal(attentionOnly.pinned[0].id, 'b-4');

            const runningOnly = api.partitionHighFanoutBranches(branches, { statusFilter: 'running' });
            assert.equal(runningOnly.filteredCount, 1);
            assert.equal(runningOnly.pinned[0].id, 'b-9');

            const searchMatch = api.partitionHighFanoutBranches(branches, { query: 'shard #21' });
            assert.equal(searchMatch.filteredCount, 1);

            const expanded = api.partitionHighFanoutBranches(branches, { expandedAll: true });
            assert.equal(expanded.isHeatmapMode, false);
            assert.equal(expanded.pinned.length, 22);
            assert.equal(expanded.tiles.length, 0);
        });
    });

    describe('4. Sub-Stage Headers, Loop Step Folding & Chunked Step Rendering', () => {
        function makePassingSteps(count, opts = {}) {
            const steps = [];
            for (let i = 1; i <= count; i++) {
                steps.push({
                    id: `st-${i}`,
                    name: opts.stepName || 'echo',
                    displayName: `Loop step ${i}`,
                    status: 'SUCCESS',
                    durationMillis: 100,
                    subStageId: opts.subStageId || null,
                    subStageName: opts.subStageName || null
                });
            }
            return steps;
        }

        it('should NOT fold stages with <= 25 steps', () => {
            const steps = makePassingSteps(20);
            const plan = api.buildStepDisplayPlan(steps, { subStages: [] }, {}, {});
            assert.equal(plan.foldedGroupsCount, 0);
            assert.equal(plan.entries.length, 20);
        });

        it('should fold consecutive passing leaf steps (>= 6) while keeping failed, slowest, and target steps visible', () => {
            const steps = makePassingSteps(32);
            steps[12].status = 'FAILED'; // st-13
            const rt = { slowestStepId: 'st-25', leaf: {}, containerActive: {} };

            const plan = api.buildStepDisplayPlan(steps, { subStages: [] }, rt, { targetStepId: 'st-20' });
            assert.ok(plan.foldedGroupsCount >= 2, 'Should fold consecutive passing runs');

            const renderedStepIds = plan.entries.filter((e) => e.type === 'step').map((e) => e.step.id);
            assert.ok(renderedStepIds.includes('st-13'), 'Failed step must never be folded');
            assert.ok(renderedStepIds.includes('st-20'), 'Targeted step must never be folded');
            assert.ok(renderedStepIds.includes('st-25'), 'Slowest step must never be folded');

            const firstFold = plan.entries.find((e) => e.type === 'folded-group');
            assert.equal(firstFold.commonStepName, 'echo');
            assert.equal(firstFold.count, 12);
        });

        it('should emit sub-stage headers and never fold across sub-stage boundaries', () => {
            const s1 = makePassingSteps(14, { subStageId: 'sub-1', subStageName: 'Compile' });
            const s2 = makePassingSteps(14, { subStageId: 'sub-2', subStageName: 'Verify' }).map((st, idx) => ({
                ...st,
                id: `st-b-${idx + 1}`
            }));
            const stage = {
                subStages: [
                    { id: 'sub-1', name: 'Compile', status: 'SUCCESS', durationMillis: 1400, stepCount: 14 },
                    { id: 'sub-2', name: 'Verify', status: 'SUCCESS', durationMillis: 1400, stepCount: 14 }
                ]
            };

            const plan = api.buildStepDisplayPlan([...s1, ...s2], stage, {}, {});
            assert.equal(plan.showSubStageHeaders, true);
            const types = Array.from(plan.entries, (e) => e.type);
            assert.deepEqual(types, ['substage', 'folded-group', 'substage', 'folded-group']);
            assert.equal(plan.entries[0].name, 'Compile');
            assert.equal(plan.entries[2].name, 'Verify');
        });

        it('should chunk 1,000+ step lists to 150 initially and auto-expand window to include deep failing/target steps', () => {
            const entries = [];
            for (let i = 1; i <= 1200; i++) {
                entries.push({ type: 'step', step: { id: `s-${i}`, status: 'SUCCESS' } });
            }
            assert.equal(api.computeInitialChunkLimit(entries, {}), 150);

            entries[419].step.status = 'FAILED';
            assert.equal(api.computeInitialChunkLimit(entries, {}), 449,
                'Chunk window must automatically expand to include failing step at index 419 (+30 buffer)');

            assert.equal(api.computeInitialChunkLimit(entries, { priorityStepId: 's-900' }), 929,
                'Chunk window must automatically expand to include deep-linked target step');
        });
    });

    describe('5. Phase 1 CSS & No-Emoji Guardrails', () => {
        it('should define light and dark styles for nested parallel, heatmap tiles, sub-stage headers, folded steps, and chunk loader', () => {
            for (const selector of [
                '.parallel-sub-group',
                '.parallel-fanout-bar',
                '.parallel-heatmap-grid',
                '.parallel-heatmap-tile',
                '.step-substage-header',
                '.step-folded-group',
                '.step-chunk-loader',
                '.horizon-container.theme-dark .parallel-heatmap-tile',
                '.horizon-container.theme-dark .step-substage-header',
                '.horizon-container.theme-dark .step-folded-group'
            ]) {
                assert.ok(cssCode.includes(selector), `horizon-run.css must define ${selector}`);
            }
        });
    });
});
