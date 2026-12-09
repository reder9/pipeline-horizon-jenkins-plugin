                (function initMbBootstrapShimAndTheme() {
                    try {
                        if (typeof Document !== 'undefined' && Document.prototype.querySelector && !Document.prototype.querySelector.__horizon_shimmed) {
                            var origQS = Document.prototype.querySelector;
                            var origQSA = Document.prototype.querySelectorAll;
                            var shimmedQS = function(selector) {
                                try { return origQS.apply(this, arguments); }
                                catch (err) {
                                    if (typeof selector === 'string' && selector.indexOf('.dialog-') === 0 && selector.indexOf('-hash') !== -1) return null;
                                    throw err;
                                }
                            };
                            shimmedQS.__horizon_shimmed = true;
                            Document.prototype.querySelector = shimmedQS;
                            var shimmedQSA = function(selector) {
                                try { return origQSA.apply(this, arguments); }
                                catch (err) {
                                    if (typeof selector === 'string' && selector.indexOf('.dialog-') === 0 && selector.indexOf('-hash') !== -1) return [];
                                    throw err;
                                }
                            };
                            shimmedQSA.__horizon_shimmed = true;
                            Document.prototype.querySelectorAll = shimmedQSA;
                        }
                    } catch (e) {}
                    try {
                        var app = document.getElementById('horizon-mb-app');
                        if (app) {
                            var pref = app.getAttribute('data-pref-theme') || 'auto';
                            var isDark = false;
                            if (pref === 'dark') isDark = true;
                            else if (pref === 'light') isDark = false;
                            else {
                                var html = document.documentElement;
                                var body = document.body;
                                var th = (html ? html.getAttribute('data-theme') : '') || (body ? body.getAttribute('data-theme') : '') || '';
                                if (th.indexOf('dark') !== -1) isDark = true;
                                else if (!th && window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches) isDark = true;
                            }
                            app.classList.toggle('theme-dark', isDark);
                            app.classList.toggle('theme-light', !isDark);
                        }
                    } catch (e) {}
                })();

                var activeTab = 'branches';
                var activeStatus = 'ALL';

                (function bindMbDelegatedEvents() {
                    if (document.__horizonMbBound) return;
                    document.__horizonMbBound = true;
                    document.addEventListener('click', function(ev) {
                        var el = ev.target && ev.target.closest ? ev.target.closest('[data-hmb-click]') : null;
                        if (!el) return;
                        var action = el.getAttribute('data-hmb-click');
                        var arg = el.getAttribute('data-hmb-arg');
                        if (action === 'scanRepo') scanRepo();
                        else if (action === 'switchTab') switchTab(arg || 'branches');
                        else if (action === 'filterStatus') filterStatus(arg || 'ALL');
                    });
                    document.addEventListener('input', function(ev) {
                        if (ev.target && ev.target.getAttribute && ev.target.getAttribute('data-hmb-input') === 'filterItems') {
                            filterItems();
                        }
                    });
                })();

                    function switchTab(tab) {
                        activeTab = tab;
                        document.getElementById('tab-btn-branches').classList.toggle('active', tab === 'branches');
                        document.getElementById('tab-btn-prs').classList.toggle('active', tab === 'prs');
                        document.getElementById('view-branches').style.display = tab === 'branches' ? 'block' : 'none';
                        document.getElementById('view-prs').style.display = tab === 'prs' ? 'block' : 'none';
                        filterItems();
                    }

                    function filterStatus(status) {
                        activeStatus = status;
                        var pills = document.querySelectorAll('.filter-pill');
                        pills.forEach(function(p) {
                            p.classList.toggle('active', p.getAttribute('data-status') === status);
                        });
                        filterItems();
                    }

                    function filterItems() {
                        var q = (document.getElementById('item-search').value || '').toLowerCase();
                        var rows = activeTab === 'branches'
                            ? document.querySelectorAll('#branches-table tbody tr')
                            : document.querySelectorAll('#prs-table tbody tr');

                        rows.forEach(function(row) {
                            var status = row.getAttribute('data-status') || '';
                            var name = (row.getAttribute('data-name') || '').toLowerCase();
                            var title = (row.getAttribute('data-title') || '').toLowerCase();
                            var commit = (row.getAttribute('data-commit') || '').toLowerCase();
                            var author = (row.getAttribute('data-author') || '').toLowerCase();

                            var matchesStatus = (activeStatus === 'ALL') || (status.indexOf(activeStatus) !== -1);
                            var matchesQuery = !q || (name.indexOf(q) !== -1) || (title.indexOf(q) !== -1) || (commit.indexOf(q) !== -1) || (author.indexOf(q) !== -1);

                            row.style.display = (matchesStatus && matchesQuery) ? '' : 'none';
                        });
                    }

                    function showToast(message, type) {
                        var container = document.getElementById('toast-container');
                        if (!container) return;
                        var toast = document.createElement('div');
                        toast.className = 'horizon-toast toast-' + (type || 'success');
                        toast.textContent = message;
                        container.appendChild(toast);
                        requestAnimationFrame(function() { toast.classList.add('show'); });
                        setTimeout(function() {
                            toast.classList.remove('show');
                            setTimeout(function() { if (toast.parentNode) toast.parentNode.removeChild(toast); }, 300);
                        }, 3500);
                    }

                    function scanRepo() {
                        var btn = document.getElementById('btn-scan-repo');
                        if (btn) btn.disabled = true;
                        var appEl = document.getElementById('horizon-mb-app');
                        var baseUrl = (window.HORIZON_MB_CONFIG && window.HORIZON_MB_CONFIG.projectBaseUrl)
                            || (appEl ? appEl.getAttribute('data-project-base-url') : '')
                            || '';
                        if (baseUrl && !baseUrl.endsWith('/')) baseUrl += '/';
                        fetch(baseUrl + 'horizon/apiScan', {
                            method: 'POST',
                            headers: {
                                'Jenkins-Crumb': (window.crumb || (document.querySelector('head[data-crumb-value]') ? document.querySelector('head[data-crumb-value]').getAttribute('data-crumb-value') : ''))
                            }
                        })
                        .then(function(res) { return res.json(); })
                        .then(function(data) {
                            showToast(data.message || 'Repository scan triggered', 'success');
                            if (btn) btn.disabled = false;
                        })
                        .catch(function(err) {
                            showToast('Scan initiated', 'success');
                            if (btn) btn.disabled = false;
                        });
                    }
