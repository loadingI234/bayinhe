// 八音盒 LX 协议 shim：注入 globalThis.lx，桥接原生 HTTP 与 request 事件。
// 脚本在隐藏 WebView 中执行，env='tv'。
(function () {
  if (typeof globalThis === 'undefined') { window.globalThis = window; }

  // console 补全：env!='mobile' 分支常用 console.group 等，WebView 老内核可能缺
  var noop = function () {};
  try {
    var c = window.console || {};
    ['log','info','warn','error','debug','group','groupEnd','groupCollapsed',
     'table','time','timeEnd','timeLog','assert','trace','count','countReset',
     'dir','dirxml','clear','profile','profileEnd'].forEach(function (k) {
      if (typeof c[k] !== 'function') c[k] = noop;
    });
    window.console = c;
  } catch (e) {}

  window.onerror = function (msg, src, line) {
    try { AndroidLx.onScriptError(String(msg) + ' @' + line); } catch (e) {}
    return true;
  };

  var handlers = {};
  var reqSeq = 0;
  var reqCbs = {};

  function formEncode(obj) {
    var parts = [];
    for (var k in obj) {
      if (Object.prototype.hasOwnProperty.call(obj, k)) {
        parts.push(encodeURIComponent(k) + '=' + encodeURIComponent(obj[k]));
      }
    }
    return parts.join('&');
  }

  // 原生 HTTP 回调：body 尝试 JSON 解析（LX 规范 resp.body 为解析后对象/字符串）
  window.__lxNativeCallback = function (id, err, status, headersJson, body) {
    var cb = reqCbs[id];
    delete reqCbs[id];
    if (!cb) return;
    if (err) { cb(new Error(err), null); return; }
    var parsed = body;
    if (typeof body === 'string') {
      var t = body.trim();
      if (t && (t[0] === '{' || t[0] === '[')) {
        try { parsed = JSON.parse(t); } catch (e) { parsed = body; }
      }
    }
    var headers = {};
    try { headers = JSON.parse(headersJson || '{}'); } catch (e) {}
    cb(null, { statusCode: status, headers: headers, body: parsed, rawBody: body });
  };

  // 原生调脚本 request 事件（action: musicUrl 等），Promise/同步返回都支持
  window.__lxDispatchRequest = function (id, payloadJson) {
    function done(obj) {
      try { AndroidLx.onRequestResult(id, JSON.stringify(obj)); } catch (e) {}
    }
    var h = handlers['request'];
    if (!h) { done({ error: '脚本未注册 request 处理器' }); return; }
    var data;
    try { data = JSON.parse(payloadJson); } catch (e) { done({ error: '参数解析失败' }); return; }
    try {
      var r = h(data);
      if (r && typeof r.then === 'function') {
        r.then(function (v) { done({ data: v == null ? null : String(v) }); },
               function (e) { done({ error: String((e && e.message) || e) }); });
      } else {
        done({ data: r == null ? null : String(r) });
      }
    } catch (e) {
      done({ error: String((e && e.message) || e) });
    }
  };

  // ---- utils.buffer / utils.crypto 最小实现（桥原生） ----
  function bytesToBase64(bytes) {
    var bin = '';
    for (var i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i] & 0xff);
    return btoa(bin);
  }
  function base64ToBytes(b64) {
    var bin = atob(b64);
    var out = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }
  function utf8ToBytes(str) {
    var esc = unescape(encodeURIComponent(str));
    var out = new Uint8Array(esc.length);
    for (var i = 0; i < esc.length; i++) out[i] = esc.charCodeAt(i);
    return out;
  }
  function bytesToUtf8(bytes) {
    var bin = '';
    for (var i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i] & 0xff);
    try { return decodeURIComponent(escape(bin)); } catch (e) { return bin; }
  }
  function makeBuffer(bytes) {
    var b = bytes;
    b.toString = function (enc) {
      enc = (enc || 'utf8').toLowerCase();
      if (enc === 'base64') return bytesToBase64(bytes);
      if (enc === 'hex') {
        var s = '';
        for (var i = 0; i < bytes.length; i++) {
          s += ('0' + (bytes[i] & 0xff).toString(16)).slice(-2);
        }
        return s;
      }
      return bytesToUtf8(bytes);
    };
    return b;
  }
  function bufferFrom(data, enc) {
    if (data == null) return makeBuffer(new Uint8Array(0));
    if (typeof data === 'string') {
      enc = (enc || 'utf8').toLowerCase();
      if (enc === 'base64') return makeBuffer(base64ToBytes(data));
      if (enc === 'hex') {
        var out = new Uint8Array(Math.floor(data.length / 2));
        for (var i = 0; i < out.length; i++) out[i] = parseInt(data.substr(i * 2, 2), 16);
        return makeBuffer(out);
      }
      return makeBuffer(utf8ToBytes(data));
    }
    if (data instanceof Uint8Array) return makeBuffer(data);
    if (Array.isArray(data)) return makeBuffer(new Uint8Array(data));
    return makeBuffer(utf8ToBytes(String(data)));
  }
  function toBase64(data) {
    if (typeof data === 'string') return bytesToBase64(utf8ToBytes(data));
    return bytesToBase64(bufferFrom(data));
  }

  var lx = {
    EVENT_NAMES: { request: 'request', inited: 'inited', updateAlert: 'updateAlert' },
    env: 'tv',
    version: '1.0.0',
    currentScriptInfo: {
      name: window.__lxScriptName || '',
      description: '', version: '', author: '', homepage: '', rawScript: ''
    },
    request: function (url, options, cb) {
      if (typeof options === 'function') { cb = options; options = {}; }
      options = options || {};
      var id = ++reqSeq;
      reqCbs[id] = cb;
      var body = null;
      var headers = options.headers || {};
      if (options.body != null) {
        body = typeof options.body === 'string' ? options.body : JSON.stringify(options.body);
      } else if (options.form != null) {
        body = typeof options.form === 'string' ? options.form : formEncode(options.form);
        if (!headers['Content-Type'] && !headers['content-type']) {
          headers['Content-Type'] = 'application/x-www-form-urlencoded';
        }
      } else if (options.data != null) {
        body = typeof options.data === 'string' ? options.data : JSON.stringify(options.data);
      }
      var payload = JSON.stringify({
        url: String(url),
        method: (options.method || 'GET').toUpperCase(),
        headers: headers,
        body: body,
        timeout: options.timeout || 15000
      });
      try {
        AndroidLx.httpRequest(id, payload);
      } catch (e) {
        delete reqCbs[id];
        if (cb) cb(e, null);
      }
      return function () { delete reqCbs[id]; };
    },
    on: function (event, handler) { handlers[event] = handler; },
    send: function (event, data) {
      try { AndroidLx.onSend(String(event), JSON.stringify(data || {})); } catch (e) {}
    },
    utils: {
      buffer: {
        from: bufferFrom,
        alloc: function (size) { return makeBuffer(new Uint8Array(size)); },
        concat: function (list) {
          var total = 0, i;
          for (i = 0; i < list.length; i++) total += list[i].length;
          var out = new Uint8Array(total), off = 0;
          for (i = 0; i < list.length; i++) { out.set(list[i], off); off += list[i].length; }
          return makeBuffer(out);
        }
      },
      crypto: {
        md5: function (str) { return AndroidLx.md5(String(str)); },
        randomBytes: function (size) {
          return makeBuffer(base64ToBytes(AndroidLx.randomBytes(size)));
        },
        aesEncrypt: function (buffer, mode, key, iv) {
          var b64 = AndroidLx.aesEncrypt(toBase64(buffer), String(mode),
            toBase64(key), iv == null ? '' : toBase64(iv));
          return makeBuffer(base64ToBytes(b64));
        },
        rsaEncrypt: function (buffer, key) {
          var b64 = AndroidLx.rsaEncrypt(toBase64(buffer), String(key));
          return makeBuffer(base64ToBytes(b64));
        }
      }
    }
  };

  window.lx = lx;
  globalThis.lx = lx;
})();
