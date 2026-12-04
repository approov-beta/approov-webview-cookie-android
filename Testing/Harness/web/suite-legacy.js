//
// MIT License
//
// Copyright (c) 2016-present, Approov Ltd.
//
// Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files
// (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge,
// publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so,
// subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
// MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR
// ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH
// THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

/* ES5 subset of suite.js for pre-2017 WebViews (no fetch/arrow/async). Same harness channel, same backend. */
(function () {
  function log(m) { try { document.getElementById('log').textContent += m + '\n'; } catch (e) {} console.log('[suite] ' + m); }
  function status(m) { try { document.getElementById('status').textContent = m; } catch (e) {} }
  function reportNative(payload) {
    var json = JSON.stringify(payload);
    if (window.Harness && window.Harness.report) return window.Harness.report(json);
    log('no native harness channel; result: ' + json);
  }
  var cfg = {};
  try { cfg = window.__harnessConfig || (window.Harness && window.Harness.config ? JSON.parse(window.Harness.config()) : {}); } catch (e) { cfg = {}; }
  var api = cfg.api || (location.protocol === 'https:' ? location.origin : 'https://localhost:18843');
  var api2 = cfg.api2 || 'https://localhost:18844';
  var crossSite = cfg.crossSite || 'https://127.0.0.1:18843';
  var loopSeconds = Number(cfg.loop || 45), lifetime = Number(cfg.lifetime || 20);
  var universal = String(cfg.universal) === '1', hooked = String(cfg.hook) !== '0';
  var run = Date.now().toString(36) + Math.random().toString(36).slice(2, 6);
  function cid(n) { return run + '-' + n; }
  var results = [], obs = { href: location.href, userAgent: navigator.userAgent, config: cfg, run: run, legacySuite: true };
  function check(name, actual, expected, extra) { var r = { name: name, passed: actual === expected, actual: actual, expected: expected }; if (extra) for (var k in extra) r[k] = extra[k]; results.push(r); log((r.passed ? 'PASS ' : 'FAIL ') + name + (extra ? ' ' + JSON.stringify(extra) : '')); }
  function xhr(method, url, withCredentials, body) {
    return new Promise(function (resolve) {
      var x = new XMLHttpRequest();
      try {
        x.open(method, url, true); x.withCredentials = withCredentials !== false;
        x.setRequestHeader('X-Client-Time', String(Date.now()));
        x.onloadend = function () { var b = null; try { b = JSON.parse(x.responseText); } catch (e) {} resolve({ status: x.status, body: b }); };
        x.send(body || null);
      } catch (e) { resolve({ status: 0, error: String(e) }); }
    });
  }
  function accepted(row) { return !!row && (row.tokenStatus === 'ok' || row.tokenStatus === 'unverified'); }
  function recorded(name, minCount) {
    minCount = minCount || 1; var deadline = Date.now() + 4000;
    return new Promise(function (resolve) {
      (function poll() {
        xhr('GET', api + '/requests?case=' + encodeURIComponent(cid(name)), false).then(function (r) {
          var rows = (r.body || []).filter(function (x) { return x.method !== 'OPTIONS'; });
          if (rows.length >= minCount || Date.now() > deadline) resolve(rows); else setTimeout(poll, 150);
        });
      })();
    });
  }
  function loadImage(url) { return new Promise(function (resolve) { var img = new Image(); img.onload = function () { resolve(true); }; img.onerror = function () { resolve(false); }; img.src = url; }); }
  function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
  function minRemaining(rows) { var m = null; rows.forEach(function (x) { if (typeof x.remainingDevice === 'number' && (m === null || x.remainingDevice < m)) m = x.remainingDevice; }); return m; }

  status('running legacy ' + (cfg.mode || 'suite'));
  var r, skew = 0;
  xhr('GET', api + '/time', false).then(function (t) {
    if (t.body && t.body.now) { obs.serverTime = t.body.now; skew = Date.now() / 1000 - t.body.now; obs.clientSkewSeconds = Math.round(skew * 1000) / 1000; }
    return xhr('GET', api + '/api/echo?case=' + cid('xhr_same_host'));
  }).then(function (res) {
    r = res; obs.tokenInfo = r.body;
    check('xhr_same_host_accepted', r.status, 200, { tokenStatus: r.body && r.body.tokenStatus, remaining: r.body && r.body.remaining });
    return xhr('POST', api2 + '/api/echo?case=' + cid('xhr_other_port'), true, 'x=1');
  }).then(function (res) {
    check('xhr_same_site_other_port_accepted', res.status, 200);
    return loadImage(api + '/api/pixel.png?case=' + cid('img') + '&t=' + Date.now());
  }).then(function () { return recorded('img'); }).then(function (rows) {
    check('img_subresource_accepted', accepted(rows[0]), true, { status: rows[0] && rows[0].tokenStatus });
    return xhr('GET', api2 + '/api/echo?case=' + cid('omit'), false);
  }).then(function (res) {
    check('request_without_cookie_rejected_401', res.status, 401, { tokenStatus: res.body && res.body.tokenStatus });
    check('token_hidden_from_document_cookie', document.cookie.indexOf('Approov') !== -1, false, { documentCookie: document.cookie });
    return xhr('GET', crossSite + '/api/echo?case=' + cid('cross_site'));
  }).then(function (res) {
    check('cookie_not_sent_cross_site', res.status, 401, { tokenStatus: res.body && res.body.tokenStatus, httpStatus: res.status });
    var burst = []; for (var i = 0; i < 8; i++) burst.push(xhr('GET', api + '/api/echo?case=' + cid('burst') + '&i=' + i));
    return Promise.all(burst);
  }).then(function (burst) {
    check('concurrent_burst_all_accepted', burst.every(function (x) { return x.status === 200; }), true, { statuses: burst.map(function (x) { return x.status; }) });
    status('freshness loop ' + loopSeconds + 's');
    var t0 = Date.now(), i = 0, hookedResults = [], autoResults = [];
    return new Promise(function (resolve) {
      (function step() {
        if (Date.now() - t0 >= loopSeconds * 1000) return resolve({ hookedResults: hookedResults, autoResults: autoResults, iterations: i });
        i++;
        xhr('GET', api + '/api/echo?case=' + cid('loop_hooked') + '&i=' + i).then(function (h) {
          hookedResults.push(h);
          return loadImage(api + '/api/pixel.png?case=' + cid('loop_auto') + '&i=' + i + '&t=' + Date.now());
        }).then(function (ok) { autoResults.push(ok); return sleep(1000); }).then(step);
      })();
    });
  }).then(function (loop) {
    return Promise.all([recorded('loop_hooked', loop.hookedResults.length), recorded('loop_auto', loop.autoResults.length)]).then(function (rows) {
      var hookedRows = rows[0], autoRows = rows[1], expectedRotations = Math.max(1, Math.floor(loopSeconds / lifetime));
      // Freshness is judged in device time (mock tokens are minted with the device clock): remaining + client-server skew.
      var deviceTime = function (list) { list.forEach(function (x) {
        if (typeof x.remainingClient === 'number') { x.remainingDevice = x.remainingClient; x.expiredDevice = x.remainingDevice < 0; }
        else if (typeof x.remaining === 'number') { x.remainingDevice = Math.round((x.remaining + skew) * 1000) / 1000; x.expiredDevice = x.remainingDevice < 0; }
        else x.expiredDevice = x.tokenStatus === 'expired';
      }); };
      deviceTime(hookedRows); deviceTime(autoRows);
      var tokens = {}; hookedRows.concat(autoRows).forEach(function (x) { if (x.tokenHash) tokens[x.tokenHash] = 1; });
      obs.loop = { iterations: loop.iterations, hookedAccepted: loop.hookedResults.filter(function (x) { return x.status === 200; }).length, hookedTotal: loop.hookedResults.length,
        autonomousAccepted: autoRows.filter(accepted).length, autonomousTotal: autoRows.length, autonomousMissingCookie: autoRows.filter(function (x) { return !x.cookiePresent; }).length,
        autonomousExpired: autoRows.filter(function (x) { return x.expiredDevice; }).length, hookedExpired: hookedRows.filter(function (x) { return x.expiredDevice; }).length, clockSkewSeconds: skew,
        autonomousExpiredServerClock: autoRows.filter(function (x) { return x.tokenStatus === 'expired'; }).length, hookedExpiredServerClock: hookedRows.filter(function (x) { return x.tokenStatus === 'expired'; }).length,
        hookedMinRemaining: minRemaining(hookedRows), autonomousMinRemaining: minRemaining(autoRows), distinctTokens: Object.keys(tokens).length, expectedRotations: expectedRotations,
        autonomousPattern: autoRows.map(function (x) { return x.cookiePresent ? (x.expiredDevice ? 'E' : 'o') : '_'; }).join('') };
      check('page_requests_never_expired_token', obs.loop.hookedExpired, 0, { minRemainingDeviceClock: obs.loop.hookedMinRemaining, expiredByServerClock: obs.loop.hookedExpiredServerClock, clockSkew: skew });
      check('autonomous_requests_never_expired_token', obs.loop.autonomousExpired, 0, { minRemainingDeviceClock: obs.loop.autonomousMinRemaining, expiredByServerClock: obs.loop.autonomousExpiredServerClock, missingCookie: obs.loop.autonomousMissingCookie, total: obs.loop.autonomousTotal });
      check('token_rotation_observed', obs.loop.distinctTokens >= expectedRotations, true, { distinct: obs.loop.distinctTokens, expected: expectedRotations });
      if (hooked || universal) check('page_requests_all_accepted_with_per_request_preparation', obs.loop.hookedAccepted === obs.loop.hookedTotal, true, { accepted: obs.loop.hookedAccepted, total: obs.loop.hookedTotal });
      else check('page_requests_gap_bounded_backstop_only', obs.loop.hookedAccepted >= obs.loop.hookedTotal - expectedRotations - 1, true, { accepted: obs.loop.hookedAccepted, total: obs.loop.hookedTotal });
      if (universal) check('autonomous_requests_all_accepted_universal_preparation', obs.loop.autonomousMissingCookie, 0, { total: obs.loop.autonomousTotal });
      else check('autonomous_gap_bounded_backstop', obs.loop.autonomousMissingCookie <= expectedRotations + 1, true, { missing: obs.loop.autonomousMissingCookie });
    });
  }).catch(function (error) {
    results.push({ name: 'suite_exception', passed: false, error: String(error && error.stack || error) }); log('EXCEPTION ' + error);
  }).then(function () {
    status('done: ' + results.filter(function (x) { return !x.passed; }).length + ' failed of ' + results.length);
    reportNative({ results: results, observations: obs });
  });
})();
