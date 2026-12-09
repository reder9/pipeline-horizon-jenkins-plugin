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

const jsContent = fs.readFileSync(JS_PATH, 'utf8');
const cssContent = fs.readFileSync(CSS_PATH, 'utf8');
const jellyContent = fs.readFileSync(JELLY_PATH, 'utf8');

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

function loadPhase2Functions() {
    const fnNames = [
        'middleEllipsis',
        'isStageAttentionStatus',
        'shouldHideStageByFilters',
        'hasSyntheticStages',
        'buildStageTriageBadgesHtml',
        'buildStepTriageBadgesHtml',
        'buildDownstreamBuildCardHtml',
        'highlightLogSearchSnippet',
        'groupLogSearchMatchesByStage',
        'isFoldablePassingStep'
    ];
    const prelude = `
        function escapeHtml(s) {
            if (s === null || s === undefined) return '';
            return String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;');
        }
        function formatDuration(ms) { return ms >= 1000 ? (ms / 1000).toFixed(1) + 's' : (ms + 'ms'); }
        function isStepGroup(step) { return !!(step && step.block && step.childStepsCount > 0); }
    `;
    const body = fnNames.map((n) => extractFunctionSource(jsContent, n)).join('\n\n');
    const exportsTail = `\n({ ${fnNames.join(', ')} });`;
    const ctx = vm.createContext({});
    return vm.runInContext(prelude + '\n' + body + exportsTail, ctx);
}

const api = loadPhase2Functions();

describe('Phase 2 — Triage Powertools & Strict CSP Regression Tests', () => {
    describe('1. PRE / POST Synthetic Stage Filtering', () => {
        it('should hide passing PRE/POST stages when hideSynthetic is enabled', () => {
            assert.equal(api.shouldHideStageByFilters({ syntheticType: 'PRE', status: 'SUCCESS' }, false, true), true);
            assert.equal(api.shouldHideStageByFilters({ syntheticType: 'POST', status: 'SUCCESS' }, false, true), true);
            assert.equal(api.shouldHideStageByFilters({ syntheticType: null, status: 'SUCCESS' }, false, true), false);
            assert.equal(api.shouldHideStageByFilters({ syntheticType: 'PRE', status: 'SUCCESS' }, false, false), false);
        });

        it('should NEVER hide failing, unstable, aborted, or running PRE/POST stages', () => {
            for (const status of ['FAILED', 'FAILURE', 'UNSTABLE', 'ABORTED', 'IN_PROGRESS', 'PAUSED_INPUT']) {
                assert.equal(
                    api.shouldHideStageByFilters({ syntheticType: 'POST', status }, false, true),
                    false,
                    `POST stage with status ${status} must always remain visible`
                );
            }
        });

        it('should detect synthetic stages recursively across nested parallel branches', () => {
            assert.equal(api.hasSyntheticStages([{ id: '1', name: 'Build', children: [] }]), false);
            assert.equal(api.hasSyntheticStages([
                { id: '1', name: 'Parallel', children: [{ id: '2', name: 'Declarative: Post Actions', syntheticType: 'POST' }] }
            ]), true);
        });
    });

    describe('2. Retry, Timeout, Synthetic & Downstream Badges', () => {
        it('should render PRE/POST, Retried, Timed Out, and Downstream badges on Stage Cards', () => {
            const html = api.buildStageTriageBadgesHtml({
                syntheticType: 'POST',
                retryCount: 2,
                timedOut: true,
                timeoutLimit: '30s',
                downstreamBuilds: [
                    { displayName: 'deploy-prod #9', status: 'FAILED' },
                    { displayName: 'smoke-test #4', status: 'SUCCESS' }
                ]
            });
            assert.match(html, /stage-badge-synthetic synthetic-post/);
            assert.match(html, /Retried 2x/);
            assert.match(html, /Timed Out \(30s\)/);
            assert.match(html, /stage-badge-downstream db-failed/);
            assert.match(html, /2 downstream/);
        });

        it('should render Attempt X/Y and Timed Out badges on Step Rows', () => {
            const html = api.buildStepTriageBadgesHtml({
                name: 'sh',
                retryAttempt: 2,
                retryTotal: 3,
                timedOut: true,
                timeoutLimit: '15s'
            });
            assert.match(html, /step-badge-retry is-retried/);
            assert.match(html, /Attempt 2\/3/);
            assert.match(html, /step-badge-timeout-hit/);
            assert.match(html, /Timed Out \(15s\)/);
        });

        it('should render Downstream Build Card with Open in Horizon and Classic links', () => {
            const html = api.buildDownstreamBuildCardHtml({
                jobFullName: 'services/api-deploy',
                displayName: 'services/api-deploy #42',
                buildNumber: 42,
                status: 'SUCCESS',
                url: 'job/services/job/api-deploy/42/',
                horizonUrl: 'job/services/job/api-deploy/42/horizon/',
                durationMillis: 4500
            }, '/jenkins/');
            assert.match(html, /step-downstream-card status-SUCCESS/);
            assert.match(html, /href="\/jenkins\/job\/services\/job\/api-deploy\/42\/horizon\/"/);
            assert.match(html, /Open in Horizon/);
            assert.match(html, /href="\/jenkins\/job\/services\/job\/api-deploy\/42\/"/);
            assert.match(html, /4\.5s/);
        });

        it('should never fold steps that are retried (>1), timed out, or trigger downstream builds', () => {
            assert.equal(api.isFoldablePassingStep({ id: '1', status: 'SUCCESS' }, {}, null), true);
            assert.equal(api.isFoldablePassingStep({ id: '2', status: 'SUCCESS', retryAttempt: 2, retryTotal: 3 }, {}, null), false);
            assert.equal(api.isFoldablePassingStep({ id: '3', status: 'SUCCESS', timedOut: true }, {}, null), false);
            assert.equal(api.isFoldablePassingStep({ id: '4', status: 'SUCCESS', downstreamBuild: { jobFullName: 'child' } }, {}, null), false);
        });
    });

    describe('3. Global Log Search Highlighting & Grouping', () => {
        it('should safely escape HTML and wrap exact match range with <mark class="gls-mark">', () => {
            const snippet = api.highlightLogSearchSnippet('Error: <script>alert(1)</script> TIMEOUT here', 33, 7);
            assert.ok(!snippet.includes('<script>'), 'Raw HTML tags must be escaped');
            assert.ok(snippet.includes('&lt;script&gt;'), 'Escaped tag text should be preserved');
            assert.ok(snippet.includes('<mark class="gls-mark">TIMEOUT</mark>'), 'Match slice must be wrapped in mark');
        });

        it('should group flat log search matches by stage preserving order', () => {
            const groups = api.groupLogSearchMatchesByStage([
                { stageId: '10', stageName: 'Build', stageStatus: 'SUCCESS', stepId: '11', lineNumber: 3 },
                { stageId: '20', stageName: 'Test', stageStatus: 'FAILED', parentStageName: 'Matrix', stepId: '21', lineNumber: 8 },
                { stageId: '10', stageName: 'Build', stageStatus: 'SUCCESS', stepId: '12', lineNumber: 15 }
            ]);
            assert.equal(groups.length, 2);
            assert.equal(groups[0].stageId, '10');
            assert.equal(groups[0].items.length, 2);
            assert.equal(groups[1].stageId, '20');
            assert.equal(groups[1].parentStageName, 'Matrix');
            assert.equal(groups[1].items.length, 1);
        });
    });

    describe('4. Jenkins 2.5xx Strict CSP, CSS & No-Emoji Guardrails', () => {
        it('should have ZERO inline <script> blocks and ZERO inline on*= event handlers in index.jelly', () => {
            const inlineScripts = jellyContent.match(/<script(?:\s[^>]*)?>/gi) || [];
            const nonExternalScripts = inlineScripts.filter((tag) => !/\bsrc=/i.test(tag));
            assert.equal(nonExternalScripts.length, 0, `Found inline <script> in index.jelly: ${nonExternalScripts.join(', ')}`);

            const inlineHandlers = jellyContent.match(/\bon(?:click|change|input|keydown|keyup|submit|mouseover|mouseout)=/gi) || [];
            assert.equal(inlineHandlers.length, 0, `Found inline event handlers in index.jelly: ${inlineHandlers.join(', ')}`);
        });

        it('should have ZERO inline on*= event handlers in horizon-run.js templates', () => {
            const inlineHandlers = jsContent.match(/\bon(?:click|change|input|keydown|keyup|submit)=/gi) || [];
            assert.equal(inlineHandlers.length, 0, `Found inline event handlers in horizon-run.js: ${inlineHandlers.join(', ')}`);
        });

        it('should define light and dark styles for Phase 2 UI and contain ZERO raw emojis', () => {
            for (const selector of [
                '.stage-badge-synthetic',
                '.stage-badge-retry',
                '.stage-badge-timeout',
                '.stage-badge-downstream',
                '.step-downstream-card',
                '.gls-modal-dialog',
                '.gls-mark',
                '.horizon-container.theme-dark .gls-modal-dialog',
                '.horizon-container.theme-dark .step-downstream-card'
            ]) {
                assert.ok(cssContent.includes(selector), `Expected CSS selector ${selector} in horizon-run.css`);
            }
            const emojiRegex = /\p{Extended_Pictographic}/gu;
            assert.equal((jsContent.match(emojiRegex) || []).length, 0, 'horizon-run.js must not contain raw emojis');
            assert.equal((cssContent.match(emojiRegex) || []).length, 0, 'horizon-run.css must not contain raw emojis');
            assert.equal((jellyContent.match(emojiRegex) || []).length, 0, 'index.jelly must not contain raw emojis');
        });
    });
});
