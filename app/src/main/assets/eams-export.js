/*
 * 几点上课 · 教务课表导出脚本（WebView 注入版）
 * 改编自浏览器用户脚本 scripts/schedule-export.user.js：
 *   - 在教务系统已登录页面同源读取并本地解析课表；
 *   - 不上传账号、密码或 Cookie；
 *   - 解析完成后通过 window.ZSJBridge 交回原生 App（而非下载文件）。
 * baseUrl() 依据当前页动态保留 /eams/ 之前的代理前缀，不写死代理加密段。
 */
(function () {
  'use strict';

  if (window.ZSJExport && window.ZSJExport.__installed) {
    window.ZSJExport.installButton();
    return;
  }

  var TIME_SLOTS = [
    ['07:50', '08:35'], ['08:45', '09:30'], ['09:50', '10:35'], ['10:45', '11:30'],
    ['11:31', '12:15'], ['14:00', '14:45'], ['14:55', '15:40'], ['16:00', '16:45'],
    ['16:55', '17:40'], ['19:15', '20:00'], ['20:10', '20:55'], ['21:05', '21:50']
  ].map(function (t, i) { return { number: i + 1, startTime: t[0], endTime: t[1] }; });

  var MAX_DOC_HTML = 260000;
  var MAX_FRAME_HTML = 150000;
  var MAX_RESP_TEXT = 450000;

  function clipText(text, limit) {
    var str = typeof text === 'string' ? text : String(text == null ? '' : text);
    if (str.length <= limit) return { text: str, length: str.length, truncated: false };
    return { text: str.slice(0, limit), length: str.length, truncated: true };
  }

  function sanitizeHtml(html) {
    if (!html) return '';
    // 防止极端情况下密码框带有 value 属性进入原始 HTML
    return String(html).replace(/(<input\b[^>]*type\s*=\s*["']?password["']?[^>]*\bvalue\s*=\s*)(["'])[^"']*\2/gi, '$1$2***$2');
  }

  function cookieNames() {
    try {
      if (!document.cookie) return [];
      return document.cookie.split(';').map(function (item) {
        return item.trim().split('=')[0];
      }).filter(Boolean).slice(0, 60);
    } catch (e) {
      return [];
    }
  }

  function capturePageSnapshot() {
    var snap = {
      capturedAt: new Date().toISOString(),
      href: '',
      origin: '',
      pathname: '',
      search: '',
      baseUrl: '',
      title: '',
      readyState: '',
      cookieNames: cookieNames(),
      hasPasswordInput: false,
      frames: []
    };
    try {
      snap.href = window.location.href;
      snap.origin = window.location.origin;
      snap.pathname = window.location.pathname;
      snap.search = window.location.search;
      snap.baseUrl = baseUrl();
      snap.title = document.title || '';
      snap.readyState = document.readyState || '';
      snap.hasPasswordInput = !!document.querySelector('input[type="password"]');
      var docHtml = document.documentElement ? sanitizeHtml(document.documentElement.outerHTML) : '';
      var clippedDoc = clipText(docHtml, MAX_DOC_HTML);
      snap.documentHtmlLength = clippedDoc.length;
      snap.documentHtmlTruncated = clippedDoc.truncated;
      snap.documentHtml = clippedDoc.text;

      var iframes = document.querySelectorAll('iframe');
      for (var i = 0; i < Math.min(iframes.length, 10); i += 1) {
        var f = iframes[i];
        var fInfo = {
          id: f.id || '',
          name: f.name || '',
          src: f.getAttribute('src') || '',
          sameOrigin: false
        };
        try {
          var fDoc = f.contentDocument;
          if (fDoc && fDoc.location) {
            fInfo.sameOrigin = true;
            fInfo.href = fDoc.location.href;
            fInfo.title = fDoc.title || '';
            var fHtml = fDoc.documentElement ? sanitizeHtml(fDoc.documentElement.outerHTML) : '';
            var clippedF = clipText(fHtml, MAX_FRAME_HTML);
            fInfo.htmlLength = clippedF.length;
            fInfo.htmlTruncated = clippedF.truncated;
            fInfo.html = clippedF.text;
          }
        } catch (err) {
          fInfo.accessError = (err && err.message) || String(err);
        }
        snap.frames.push(fInfo);
      }
    } catch (e) {
      snap.captureError = (e && e.message) || String(e);
    }
    return snap;
  }

  function createTrace(kind) {
    return {
      kind: kind,
      startedAt: new Date().toISOString(),
      finishedAt: '',
      status: 'running',
      errorMessage: '',
      errorStack: '',
      page: capturePageSnapshot(),
      events: [],
      requests: [],
      parse: {}
    };
  }

  function traceEvent(trace, message, extra) {
    if (!trace) return;
    var item = { time: new Date().toISOString(), message: message };
    if (extra !== undefined) item.extra = extra;
    trace.events.push(item);
  }

  function pickHeaders(headers) {
    var out = {};
    if (!headers || typeof headers.get !== 'function') return out;
    ['content-type', 'location', 'cache-control', 'server'].forEach(function (name) {
      var val = headers.get(name);
      if (val) out[name] = val;
    });
    return out;
  }

  function tracedFetch(trace, step, url, options) {
    var started = Date.now();
    var entry = {
      step: step,
      method: (options && options.method) || 'GET',
      requestUrl: String(url),
      requestBody: options && typeof options.body === 'string' ? options.body : '',
      startedAt: new Date().toISOString()
    };
    if (trace) trace.requests.push(entry);
    return fetch(url, options).then(function (response) {
      entry.durationMs = Date.now() - started;
      entry.status = response.status;
      entry.statusText = response.statusText || '';
      entry.ok = response.ok;
      entry.redirected = !!response.redirected;
      entry.responseUrl = response.url || '';
      entry.headers = pickHeaders(response.headers);
      return response.text().then(function (text) {
        var clipped = clipText(sanitizeHtml(text), MAX_RESP_TEXT);
        entry.responseLength = clipped.length;
        entry.responseTruncated = clipped.truncated;
        entry.responseText = clipped.text;
        return { response: response, text: text };
      });
    }, function (err) {
      entry.durationMs = Date.now() - started;
      entry.fetchError = (err && err.name ? err.name + ': ' : '') + ((err && err.message) || String(err));
      throw err;
    });
  }

  function publishTrace(trace) {
    if (!trace) return;
    trace.finishedAt = new Date().toISOString();
    window.ZSJExport.__lastTrace = trace;
    try {
      bridge('onDiagnostic', JSON.stringify(trace));
    } catch (e) {
      // 忽略桥接序列化异常，仍保留在 __lastTrace
    }
  }

  function baseUrl() {
    var url = new URL(window.location.href);
    var index = url.pathname.search(/\/eams(?:\/|$)/);
    return index >= 0 ? url.origin + url.pathname.slice(0, index) : url.origin;
  }

  function eamsPath(path) { return baseUrl() + '/eams' + path; }

  function splitArgs(source) {
    var args = [], current = '', depth = 0, quote = null, escaped = false;
    for (var i = 0; i < source.length; i += 1) {
      var ch = source[i];
      if (quote) {
        current += ch;
        if (escaped) escaped = false;
        else if (ch === '\\') escaped = true;
        else if (ch === quote) quote = null;
      } else if (ch === '"' || ch === "'") { quote = ch; current += ch; }
      else if ('([{'.indexOf(ch) >= 0) { depth += 1; current += ch; }
      else if (')]}'.indexOf(ch) >= 0) { depth -= 1; current += ch; }
      else if (ch === ',' && depth === 0) { args.push(current.trim()); current = ''; }
      else current += ch;
    }
    if (current.trim()) args.push(current.trim());
    return args;
  }

  function literal(value) {
    if (!value || value.length < 2) return value || '';
    if (value.charAt(0) === '"' && value.charAt(value.length - 1) === '"') {
      try { return JSON.parse(value); } catch (e) { return value.slice(1, -1); }
    }
    if (value.charAt(0) === "'" && value.charAt(value.length - 1) === "'") return value.slice(1, -1);
    return value;
  }

  function arg(value, teachers, assistant) {
    if (!value || value === 'null') return '';
    if (value.indexOf('actTeacherName') >= 0) return teachers.join(',');
    if (value.indexOf('actTeacherId') >= 0) return '';
    if (value.indexOf('assistantName') >= 0) return assistant;
    return literal(value)
      .replace(/&quot;/g, '"').replace(/&#39;|&apos;/g, "'")
      .replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&');
  }

  function merge(courses) {
    var list = courses.map(function (c) {
      var seen = {}; var weeks = [];
      c.weeks.forEach(function (w) { if (!seen[w]) { seen[w] = 1; weeks.push(w); } });
      weeks.sort(function (a, b) { return a - b; });
      return { name: c.name, teacher: c.teacher, position: c.position, day: c.day, startSection: c.startSection, endSection: c.endSection, weeks: weeks };
    });
    function cmp(a, b) {
      return a.name.localeCompare(b.name) || a.teacher.localeCompare(b.teacher) ||
        a.position.localeCompare(b.position) || a.day - b.day ||
        a.weeks.join(',').localeCompare(b.weeks.join(',')) || a.startSection - b.startSection;
    }
    list.sort(cmp);
    var firstPass = [], current = list[0];
    for (var i = 1; i < list.length; i += 1) {
      var next = list[i];
      var same = current.name === next.name && current.teacher === next.teacher &&
        current.position === next.position && current.day === next.day &&
        current.weeks.join(',') === next.weeks.join(',');
      if (same && current.endSection + 1 === next.startSection) current.endSection = next.endSection;
      else if (!(same && current.startSection === next.startSection && current.endSection === next.endSection)) {
        firstPass.push(current); current = next;
      }
    }
    firstPass.push(current);
    firstPass.sort(function (a, b) {
      return a.name.localeCompare(b.name) || a.teacher.localeCompare(b.teacher) ||
        a.position.localeCompare(b.position) || a.day - b.day ||
        a.startSection - b.startSection || a.endSection - b.endSection;
    });
    var result = []; current = firstPass[0];
    for (var j = 1; j < firstPass.length; j += 1) {
      var n2 = firstPass[j];
      var sameSlot = current.name === n2.name && current.teacher === n2.teacher &&
        current.position === n2.position && current.day === n2.day &&
        current.startSection === n2.startSection && current.endSection === n2.endSection;
      if (sameSlot) {
        var set = {}; var mergedWeeks = [];
        current.weeks.concat(n2.weeks).forEach(function (w) { if (!set[w]) { set[w] = 1; mergedWeeks.push(w); } });
        mergedWeeks.sort(function (a, b) { return a - b; });
        current.weeks = mergedWeeks;
      } else { result.push(current); current = n2; }
    }
    result.push(current);
    return result;
  }

  function parse(html, trace, opts) {
    var allowEmpty = !!(opts && opts.allowEmpty);
    var unit = html.match(/var\s+unitCount\s*=\s*(\d+)/);
    var marshal = html.match(/marshalTable\((\d+)\s*,\s*(\d+)\s*,\s*(\d+)\)/);
    var parseInfo = {
      project: opts && opts.projectName ? opts.projectName : '',
      htmlLength: html ? html.length : 0,
      hasUnitCount: !!unit,
      unitCount: unit ? Number(unit[1]) : null,
      hasMarshalTable: !!marshal,
      marshalArgs: marshal ? [Number(marshal[1]), Number(marshal[2]), Number(marshal[3])] : null
    };
    if (trace) {
      trace.parse.courseTable = parseInfo;
      if (!trace.parse.courseTables) trace.parse.courseTables = [];
      trace.parse.courseTables.push(parseInfo);
    }
    if (!unit || !marshal) {
      if (allowEmpty) return { courses: [], totalWeeks: 0 };
      throw new Error('这个页面里没有课表数据');
    }
    var unitCount = Number(unit[1]);
    var from = Number(marshal[1]);
    var startWeek = Number(marshal[2]);
    var endWeek = Number(marshal[3]);
    var segments = html.split('new TaskActivity(');
    parseInfo.taskActivitySegments = Math.max(0, segments.length - 1);
    var raw = [];
    for (var index = 1; index < segments.length; index += 1) {
      var segment = segments[index];
      var callEnd = segment.indexOf(');');
      if (callEnd < 0) continue;
      var occupied = [];
      var reIndex = /index\s*=\s*(\d+)\s*\*\s*unitCount\s*\+\s*(\d+)\s*;/g;
      var rest = segment.slice(callEnd + 2); var m;
      while ((m = reIndex.exec(rest)) !== null) occupied.push(m);
      if (!occupied.length) continue;
      var previous = segments[index - 1];
      var declarations = []; var reT = /var\s+actTeachers\s*=\s*\[([^\]]*)\]/g; var tm;
      while ((tm = reT.exec(previous)) !== null) declarations.push(tm);
      var declaration = declarations[declarations.length - 1];
      var teachers = [];
      if (declaration) {
        var reN = /name\s*:\s*"((?:\\.|[^"])*)"/g; var nm;
        while ((nm = reN.exec(declaration[1])) !== null) teachers.push(literal('"' + nm[1] + '"'));
      }
      var assistants = []; var reA = /var\s+assistantName\s*=\s*"((?:\\.|[^"])*)"/g; var am;
      while ((am = reA.exec(previous)) !== null) assistants.push(am);
      var assistant = assistants.length ? literal('"' + assistants[assistants.length - 1][1] + '"') : '';
      var args = splitArgs(segment.slice(0, callEnd));
      if (args.length < 7) continue;
      var valid = arg(args[6], teachers, assistant);
      if (!/^[01]+$/.test(valid)) continue;
      var validStart = from + startWeek - 2;
      if (valid.slice(0, validStart).indexOf('1') >= 0 && valid.slice(validStart).indexOf('1') < 0) {
        valid = valid.slice(1) + '0';
      }
      var weeks = [];
      for (var week = startWeek; week <= endWeek; week += 1) {
        if (valid[from + week - 2] === '1') weeks.push(week);
      }
      if (!weeks.length) continue;
      var name = arg(args[3], teachers, assistant).replace(/\s*[（(][0-9A-Za-z.]{3,}[）)]\s*$/, '');
      occupied.forEach(function (match) {
        var day = Number(match[1]) + 1;
        var section = Number(match[2]) + 1;
        if (day < 1 || day > 7 || section < 1 || section > unitCount) return;
        raw.push({
          name: name,
          teacher: [arg(args[1], teachers, assistant), assistant].filter(Boolean).join(','),
          position: arg(args[5], teachers, assistant),
          day: day, startSection: section, endSection: section, weeks: weeks.slice()
        });
      });
    }
    parseInfo.rawCourseCount = raw.length;
    if (!raw.length) {
      if (allowEmpty) {
        parseInfo.mergedCourseCount = 0;
        parseInfo.totalWeeks = endWeek;
        return { courses: [], totalWeeks: endWeek };
      }
      throw new Error('这学期没有解析到任何课程');
    }
    var merged = merge(raw);
    parseInfo.mergedCourseCount = merged.length;
    parseInfo.totalWeeks = endWeek;
    return { courses: merged, totalWeeks: endWeek };
  }

  function eamsDocument(action) {
    function matches(doc) {
      return doc && doc.location && doc.location.origin === location.origin &&
        doc.location.pathname && doc.location.pathname.endsWith('/eams/' + action);
    }
    if (matches(document)) return document;
    try {
      var frame = document.getElementById('iframeMain');
      var doc = frame && frame.contentDocument;
      return matches(doc) ? doc : null;
    } catch (_) { return null; }
  }

  function calendarTerm(source) {
    var match = source.match(/semesterCalendar\s*\(\s*\{[^}]*\bvalue\s*:\s*["'](\d+)["']/);
    return match ? match[1] : '';
  }

  function semesterFrom(html, sources) {
    // 学期 id 提取（按可靠性排序，全部失败返回 null）：
    // ① 页面学期下拉框中被选中的项 ② 隐藏域 ③ 当前页 URL 参数
    // ④ 校历控件 semesterCalendar({...value}) ⑤ Cookie
    var sSelect = null;
    var select = html.match(/<select[^>]*name=["']semester\.id["'][^>]*>([\s\S]*?)<\/select>/i);
    if (select) {
      var optionRe = /<option\b[^>]*>/gi, om;
      while ((om = optionRe.exec(select[1])) !== null) {
        var value = (om[0].match(/value=["'](\d+)["']/i) || [])[1];
        if (value && /\bselected\b/i.test(om[0])) { sSelect = value; break; }
      }
    }
    var hidden = html.match(/<input[^>]*name=["']semester\.id["'][^>]*value=["'](\d+)["']/i) ||
                 html.match(/<input[^>]*value=["'](\d+)["'][^>]*name=["']semester\.id["']/i);
    var sHidden = hidden ? hidden[1] : null;
    var fromUrl = (window.location.search || '').match(/[?&]semester\.id=(\d+)/);
    var sUrl = fromUrl ? fromUrl[1] : null;
    var sCalendar = calendarTerm(html) || null;
    var cookie = (document.cookie || '').match(/semester\.id=(\d+)/);
    var sCookie = cookie ? cookie[1] : null;
    if (sources) {
      sources.select = sSelect;
      sources.hidden = sHidden;
      sources.url = sUrl;
      sources.calendar = sCalendar;
      sources.cookie = sCookie;
    }
    return sSelect || sHidden || sUrl || sCalendar || sCookie || null;
  }

  function normalizeEamsSubpath(raw) {
    if (!raw) return null;
    var cleaned = String(raw).replace(/&amp;/g, '&').trim();
    if (!cleaned || /^javascript:/i.test(cleaned)) return null;
    var idx = cleaned.indexOf('/eams/');
    if (idx >= 0) return cleaned.slice(idx + 5);
    if (cleaned.charAt(0) === '/') return cleaned;
    return '/' + cleaned;
  }

  /** 提取外壳页中 bg.Go('/eams/courseTableForStd!innerIndex.action?...', ...) 的异步内页路径。 */
  function extractInnerIndexPath(html) {
    if (!html) return null;
    var m = html.match(/bg\.Go\(\s*['"]([^'"]*courseTableForStd!(?:innerIndex|index)\.action[^'"]*)['"]/i);
    return m ? normalizeEamsSubpath(m[1]) : null;
  }

  /**
   * 识别多培养项目（如「本科」「微专业」）外壳页中的项目 Tab。
   * 只有项目数 ≥ 2 时返回列表，默认选中项排在首位；单项目返回空数组。
   */
  function extractCourseProjects(html) {
    if (!html || html.indexOf('navmenu') < 0) return [];
    var doc = new DOMParser().parseFromString(html, 'text/html');
    var links = doc.querySelectorAll('.navmenu a');
    if (!links || links.length < 2) return [];
    var innerPath = extractInnerIndexPath(html);
    var list = [];
    var seen = {};
    for (var i = 0; i < links.length; i += 1) {
      var a = links[i];
      var name = (a.textContent || '').replace(/\s+/g, ' ').trim();
      if (!name) continue;
      var selected = /\bselected\b/i.test(a.className || '');
      var rawHref = a.getAttribute('href') || '';
      var path = normalizeEamsSubpath(rawHref);
      if (path && path.indexOf('courseTableForStd') < 0) path = null;
      if (!path && selected) path = innerPath;
      if (!path) continue;
      var pidMatch = path.match(/[?&]projectId=(\d+)/i);
      var projectId = pidMatch ? pidMatch[1] : ('tab-' + i);
      if (seen[projectId]) continue;
      seen[projectId] = true;
      list.push({ id: projectId, name: name, path: path, selected: selected });
    }
    if (list.length < 2) return [];
    list.sort(function (a, b) { return (b.selected ? 1 : 0) - (a.selected ? 1 : 0); });
    return list;
  }

  function extractInfoFromHtml(html, liveDoc) {
    var ids = [];
    var reId = /addInput\(form,"ids","(\d+)"\)/g;
    var im;
    while ((im = reId.exec(html || '')) !== null) ids.push(im[1]);
    var doc = liveDoc || new DOMParser().parseFromString(html || '', 'text/html');
    var termInput = liveDoc && liveDoc.querySelector('[name="semester.id"]');
    var liveSemester = termInput && /^\d+$/.test(termInput.value) ? termInput.value : null;
    var sources = { liveInput: liveSemester };
    var semesterId = liveSemester || semesterFrom(html || '', sources);
    var projectInput = doc && doc.querySelector ? doc.querySelector('[name="project.id"]') : null;
    var projectId = projectInput && projectInput.value ? projectInput.value.trim() : '';
    var label = liveDoc && liveDoc.querySelector('input[title="学年学期"]');
    return {
      ids: ids,
      id: ids[0] || null,
      semesterId: semesterId,
      semesterSources: sources,
      projectId: /^\d+$/.test(projectId) ? projectId : '',
      termLabel: label ? label.value.trim() : '',
      hasPasswordInput: !!(doc && doc.querySelector && doc.querySelector('input[type="password"]')),
      htmlLength: html ? html.length : 0
    };
  }

  /** 拉取项目入口页并在遇到 bg.Go 外壳页时自动跟进（最多 2 层）。 */
  function fetchProjectInnerHtml(path, stepPrefix, trace, depth) {
    var level = depth || 0;
    return tracedFetch(trace, stepPrefix + (level ? '.inner' + level : ''), eamsPath(path), { credentials: 'include' })
      .then(function (r) {
        var html = r.text || '';
        var parsed = extractInfoFromHtml(html, null);
        if (parsed.id && parsed.semesterId) return { html: html, parsed: parsed };
        var nextPath = level < 2 ? extractInnerIndexPath(html) : null;
        if (nextPath && nextPath !== path) {
          traceEvent(trace, 'project:followInner', { from: path, to: nextPath });
          return fetchProjectInnerHtml(nextPath, stepPrefix, trace, level + 1);
        }
        return { html: html, parsed: parsed };
      });
  }

  function loadCourseEntry(trace) {
    var live = eamsDocument('courseTableForStd.action');
    traceEvent(trace, live ? 'studentInfo:readLiveDocument' : 'studentInfo:fetchCourseTableForStd');
    if (live) {
      return Promise.resolve({
        live: live,
        liveDocUrl: live.location ? live.location.href : '',
        html: live.documentElement.outerHTML
      });
    }
    return tracedFetch(trace, 'studentInfo.fetchPage', eamsPath('/courseTableForStd.action'), { credentials: 'include' })
      .then(function (r) {
        return { live: null, liveDocUrl: '', html: r.text || '' };
      });
  }

  function resolveProjectInfo(entry, project, trace) {
    var infoLog = {
      project: project ? project.name : '',
      projectIdHint: project ? project.id : '',
      usedLiveDocument: !!entry.live,
      liveDocUrl: entry.liveDocUrl
    };
    if (trace) {
      trace.parse.studentInfo = infoLog;
      if (!trace.parse.studentInfos) trace.parse.studentInfos = [];
      trace.parse.studentInfos.push(infoLog);
    }

    var pagePromise;
    if (!project) {
      var initial = extractInfoFromHtml(entry.html, entry.live);
      if (initial.id && initial.semesterId) {
        pagePromise = Promise.resolve({ html: entry.html, parsed: initial });
      } else {
        var inner = extractInnerIndexPath(entry.html);
        pagePromise = inner
          ? fetchProjectInnerHtml(inner, 'studentInfo.followInner', trace, 0)
          : Promise.resolve({ html: entry.html, parsed: initial });
      }
    } else {
      // 多项目场景下，始终按项目入口页拉取（确保后端 session 切换到对应项目上下文）；
      // 若刚好是 live 页面当前已打开且已渲染好内页的选中 Tab，仍可通过拉取 innerIndex 拿到最新上下文。
      pagePromise = fetchProjectInnerHtml(project.path, 'studentInfo.project.' + project.id, trace, 0);
    }

    return pagePromise.then(function (res) {
      var info = res.parsed;
      infoLog.htmlLength = info.htmlLength;
      infoLog.idsCount = info.ids.length;
      infoLog.ids = info.ids.slice(0, 5);
      infoLog.semesterId = info.semesterId;
      infoLog.semesterSources = info.semesterSources;
      infoLog.hasPasswordInput = info.hasPasswordInput;
      if (!info.id || !info.semesterId) throw new Error('没读到学生或学期信息（可能还没登录）');

      var projectHint = info.projectId || (project && /^\d+$/.test(project.id) ? project.id : '');
      var projectPromise = projectHint ? Promise.resolve(projectHint) :
        tracedFetch(trace, 'studentInfo.fetchProjectId', eamsPath('/dataQuery.action'), {
          method: 'POST', credentials: 'same-origin',
          headers: { 'Content-Type': 'application/x-www-form-urlencoded; charset=UTF-8' },
          body: 'dataType=projectId'
        }).then(function (r) { return r.response.ok ? r.text : ''; }).catch(function () { return ''; });

      return projectPromise.then(function (value) {
        value = (value || '').trim();
        infoLog.projectId = value;
        infoLog.termLabel = info.termLabel;
        return {
          id: info.id,
          semesterId: info.semesterId,
          projectName: project ? project.name : '',
          isPrimary: !project || !!project.selected,
          term: /^\d+$/.test(value) ? { projectId: value, semesterId: info.semesterId, label: info.termLabel } : null
        };
      });
    });
  }

  // WebVPN 会为 URL 对象补上代理参数。请求与页面使用同一登录会话。
  async function requestExamHtml(path, params, post, attempt, trace) {
    var url = new URL(eamsPath(path));
    var fields = new URLSearchParams(params);
    var options = {credentials: 'same-origin', cache: 'no-store'};
    if (post) {
      options.method = 'POST';
      options.headers = {'Content-Type': 'application/x-www-form-urlencoded; charset=UTF-8'};
      options.body = fields.toString();
    } else if (params) {
      url.search = fields.toString();
      options.headers = {'X-Requested-With': 'XMLHttpRequest'};
    }
    var fetched = await tracedFetch(trace, 'exam:' + path + '#' + attempt, url, options);
    var response = fetched.response;
    var html = fetched.text;
    var received = new URL(response.url);
    if (received.origin !== location.origin || received.pathname !== url.pathname ||
        response.status === 401 || response.status === 403) throw new Error('session');
    if (response.status === 429 || html.indexOf('请不要过快点击') !== -1) {
      if (attempt >= 2) throw new Error('busy');
      await new Promise(function (resolve) { setTimeout(resolve, 1500 * (attempt + 1)); });
      return requestExamHtml(path, params, post, attempt + 1, trace);
    }
    if (!response.ok) throw new Error('network');
    return html;
  }

  async function loadExamTerms(trace) {
    var html = await requestExamHtml('/stdExamTable.action', null, false, 0, trace);
    var doc = new DOMParser().parseFromString(html, 'text/html');
    var form = doc.getElementById('semesterForm');
    if (!form || doc.querySelector('input[type="password"]')) throw new Error('session');
    var tag = form.querySelector('input[id$="Semester"]');
    var selected = calendarTerm(html);
    if (!tag || !selected) throw new Error('term');
    var projectInput = form.elements.namedItem('project.id');
    var project = projectInput ? projectInput.value.trim() : '';
    if (!/^\d+$/.test(project)) {
      project = (await requestExamHtml('/dataQuery.action', {dataType: 'projectId'}, true, 0, trace)).trim();
    }
    if (!/^\d+$/.test(project)) throw new Error('term');
    var calendar = await requestExamHtml('/dataQuery.action', {
      dataType: 'semesterCalendar', tagId: tag.id, value: selected, empty: 'false'
    }, true, 0, trace);
    // 教务返回 JavaScript 对象文本。只提取学期记录，不执行响应中的脚本。
    var entries = /\{\s*["']?id["']?\s*:\s*["']?(\d+)["']?\s*,\s*["']?schoolYear["']?\s*:\s*["'](\d{4}-\d{4})["']\s*,\s*["']?name["']?\s*:\s*["']([^"']{1,12})["']\s*\}/g;
    var terms = [];
    var found;
    while ((found = entries.exec(calendar)) !== null) {
      terms.push({projectId: project, semesterId: found[1], label: found[2] + '学年' + found[3] + '学期'});
    }
    if (trace) trace.parse.exam = { selected: selected, projectId: project, termCount: terms.length };
    if (!terms.some(function (term) { return term.semesterId === selected; })) throw new Error('term');
    return {selected: selected, terms: terms.reverse()};
  }

  async function loadExams(term, trace) {
    if (!term || !/^\d+$/.test(term.projectId) || !/^\d+$/.test(term.semesterId)) throw new Error('term');
    var html = await requestExamHtml('/stdExamTable!examTable.action', {
      'project.id': term.projectId, 'semester.id': term.semesterId
    }, false, 0, trace);
    var doc = new DOMParser().parseFromString(html, 'text/html');
    if (doc.querySelector('input[type="password"]')) throw new Error('session');
    var echoed = html.match(/_paramstring\s*=\s*['"]([^'"]*)/);
    var returned = new URLSearchParams(echoed ? echoed[1] : '');
    if (returned.get('project.id') !== term.projectId || returned.get('semester.id') !== term.semesterId) {
      throw new Error('term');
    }
    var exams = parseExamTable(doc);
    if (trace) trace.parse.exam = { term: term, examCount: exams.length };
    return {term: term, exams: exams};
  }

  function parseExamTable(doc) {
    var fields = ['考试批次', '课程序号', '课程名称', '考试类别', '考试日期', '考试安排', '考试地点', '考场座位号'];
    var text = function (cell) { return cell ? cell.textContent.trim().replace(/\s+/g, ' ') : ''; };
    var indices;
    var table = Array.from(doc.querySelectorAll('table')).find(function (item) {
      var header = item.tHead && item.tHead.rows[0];
      if (!header) return false;
      var names = Array.from(header.cells, text);
      indices = fields.map(function (name) { return names.indexOf(name); });
      return indices.every(function (index) { return index >= 0; });
    });
    if (!table || !table.tBodies.length) throw new Error('format');

    var exams = [];
    for (var body of table.tBodies) {
      for (var row of body.rows) {
        if (!row.cells.length) continue; // 教务系统用没有单元格的空行表示本学期无考试。
        if (row.cells.length <= Math.max.apply(null, indices)) throw new Error('format');
        var values = indices.map(function (index) { return text(row.cells[index]); });
        var date = values[4];
        var times = values[5].match(/^((?:[01]\d|2[0-3]):[0-5]\d)\s*[~～–－-]\s*((?:[01]\d|2[0-3]):[0-5]\d)$/);
        if (!date && !values[5]) continue; // 尚未排定日期的科目不进入课表。
        if (!values[2] || !/^\d{4}-\d{2}-\d{2}$/.test(date) || !times || times[1] >= times[2]) {
          throw new Error('format');
        }
        exams.push({
          batch: values[0], courseNumber: values[1], courseName: values[2], category: values[3],
          date: date, startTime: times[1], endTime: times[2], position: values[6], seat: values[7]
        });
      }
    }
    return exams;
  }

  function requestExamData(token, term) {
    var trace = createTrace('exam');
    traceEvent(trace, term ? 'exam:loadExams' : 'exam:loadTerms', term || null);
    var operation = {token: token, result: null, trace: trace};
    window.ZSJExamRequest = operation;
    (term ? loadExams(term, trace) : loadExamTerms(trace)).then(function (result) {
      trace.status = 'success';
      publishTrace(trace);
      operation.result = result;
    }).catch(function (error) {
      trace.status = 'error';
      trace.errorMessage = (error && error.message) || String(error);
      trace.errorStack = (error && error.stack) ? String(error.stack).slice(0, 2000) : '';
      publishTrace(trace);
      operation.result = {error: error.message};
    });
  }

  function fetchCourseTable(info, trace) {
    traceEvent(trace, 'fetchCourseTable', { id: info.id, semesterId: info.semesterId });
    return tracedFetch(trace, 'fetchCourseTable', eamsPath('/courseTableForStd!courseTable.action'), {
      method: 'POST',
      credentials: 'include',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded; charset=UTF-8', 'X-Requested-With': 'XMLHttpRequest' },
      body: 'ignoreHead=1&setting.kind=std&startWeek=&semester.id=' + encodeURIComponent(info.semesterId) + '&ids=' + encodeURIComponent(info.id)
    }).then(function (fetched) {
      if (!fetched.response.ok) throw new Error('教务接口请求失败（HTTP ' + fetched.response.status + '）');
      return fetched.text;
    });
  }

  /**
   * 调用原生桥，返回是否真的送达。
   * 以前这里失败是静默的：桥不存在时脚本照样把按钮改成「已读取 N 个时段」，
   * 用户看着像成功、App 里却什么都没发生。现在由调用方按返回值决定兜底。
   */
  function bridge(name, payload) {
    try {
      if (!window.ZSJBridge || typeof window.ZSJBridge[name] !== 'function') return false;
      window.ZSJBridge[name](payload || '');
      return true;
    } catch (e) {
      return false;
    }
  }

  function removePanel() {
    var old = document.getElementById('zsj-export-panel');
    if (old && old.parentNode) old.parentNode.removeChild(old);
  }

  /** 页面内提示卡片：桥失效时原生弹窗也弹不出来，话只能在网页上说。 */
  function showPanel(title, message, json) {
    if (!document.body) return;
    removePanel();
    var box = document.createElement('div');
    box.id = 'zsj-export-panel';
    Object.assign(box.style, {
      position: 'fixed', zIndex: '2147483646', left: '12px', right: '12px', bottom: '80px',
      padding: '14px 16px', background: '#fffdf7', color: '#17322d', borderRadius: '14px',
      border: '1px solid rgba(23,50,45,.12)', boxShadow: '0 12px 30px rgba(0,0,0,.26)',
      fontSize: '14px', lineHeight: '1.6', maxHeight: '56vh', overflowY: 'auto'
    });

    var heading = document.createElement('div');
    heading.textContent = title;
    Object.assign(heading.style, { fontWeight: '700', fontSize: '15px', marginBottom: '6px' });
    box.appendChild(heading);

    var body = document.createElement('div');
    body.textContent = message;
    Object.assign(body.style, { color: '#41564f', whiteSpace: 'pre-line' });
    box.appendChild(body);

    if (json) {
      var area = document.createElement('textarea');
      area.value = json;
      area.readOnly = true;
      Object.assign(area.style, {
        width: '100%', height: '82px', marginTop: '10px', padding: '8px', boxSizing: 'border-box',
        fontSize: '12px', borderRadius: '10px', border: '1px solid rgba(23,50,45,.18)',
        background: '#f5f2ea', color: '#17322d'
      });
      box.appendChild(area);

      var copy = document.createElement('button');
      copy.textContent = '复制课表数据';
      Object.assign(copy.style, {
        marginTop: '10px', marginRight: '8px', padding: '9px 14px', border: '0', borderRadius: '11px',
        background: '#17322d', color: '#fffdf7', fontSize: '13px', fontWeight: '700'
      });
      copy.addEventListener('click', function () {
        copy.textContent = copyText(area) ? '已复制，回 App 点「读取剪贴板」' : '复制失败，请长按文本框全选';
      });
      box.appendChild(copy);
    }

    var close = document.createElement('button');
    close.textContent = '关闭';
    Object.assign(close.style, {
      marginTop: '10px', padding: '9px 14px', border: '1px solid rgba(23,50,45,.2)',
      borderRadius: '11px', background: 'transparent', color: '#41564f', fontSize: '13px'
    });
    close.addEventListener('click', removePanel);
    box.appendChild(close);

    document.body.appendChild(box);
  }

  function copyText(area) {
    try {
      area.focus();
      area.select();
      if (area.setSelectionRange) area.setSelectionRange(0, area.value.length);
      return document.execCommand('copy');
    } catch (e) {
      return false;
    }
  }

  var cachedProjectsEntry = null;

  function fetchProjectsSequentially(entry, projects, trace) {
    var multi = projects.length > 1;
    var allCourses = [];
    var maxWeeks = 0;
    var primaryTerm = null;
    var chain = Promise.resolve();
    projects.forEach(function (project) {
      chain = chain.then(function () {
        return resolveProjectInfo(entry, project, trace).then(function (info) {
          if (info.term && (!primaryTerm || info.isPrimary)) primaryTerm = info.term;
          return fetchCourseTable(info, trace).then(function (html) {
            var parsed = parse(html, trace, {
              allowEmpty: multi,
              projectName: project ? project.name : ''
            });
            allCourses = allCourses.concat(parsed.courses);
            if (parsed.totalWeeks > maxWeeks) maxWeeks = parsed.totalWeeks;
          });
        });
      });
    });
    return chain.then(function () {
      if (!allCourses.length) throw new Error('这学期没有解析到任何课程');
      var finalCourses = multi ? merge(allCourses) : allCourses;
      return {
        parsed: { courses: finalCourses, totalWeeks: maxWeeks || 20 },
        term: primaryTerm
      };
    });
  }

  function schedulePackage(result) {
    return {
      format: 'zhusijiao-schedule', version: 1, school: '',
      name: '我的课表', semesterStart: '', totalWeeks: result.parsed.totalWeeks,
      timeSlots: TIME_SLOTS, courses: result.parsed.courses, eamsTerm: result.term
    };
  }

  async function prepareDefaultProject() {
    var entry = await loadCourseEntry(null);
    var projects = extractCourseProjects(entry.html);
    var selected = projects.find(function (project) { return project.selected; });
    if (projects.length && !selected) return false;
    await resolveProjectInfo(entry, selected || null, null);
    return true;
  }

  function requestScheduleData() {
    var operation = {result: null};
    window.ZSJScheduleRequest = operation;
    var trace = createTrace('course');
    loadCourseEntry(trace).then(async function (entry) {
      // 本地课表没有记录导入时的项目组合，多项目由手动导入选择。
      if (extractCourseProjects(entry.html).length) {
        operation.result = {error: true, code: 'multiple_projects'};
        return;
      }
      operation.result = schedulePackage(await fetchProjectsSequentially(entry, [null], trace));
    }).catch(function () {
      operation.result = {error: true};
    });
  }

  function run(options) {
    var button = window.ZSJExport.__button;
    var requestedIds = options && Array.isArray(options.projectIds) && options.projectIds.length
      ? options.projectIds.map(String)
      : null;
    var trace = createTrace('course');
    removePanel();
    if (button) { button.disabled = true; button.textContent = '正在读取课表…'; }
    bridge('onLog', 'start');
    traceEvent(trace, 'run:start', requestedIds ? { projectIds: requestedIds } : null);

    var entryPromise = (requestedIds && cachedProjectsEntry)
      ? Promise.resolve(cachedProjectsEntry)
      : loadCourseEntry(trace).then(function (entry) {
          var projects = extractCourseProjects(entry.html);
          var state = { entry: entry, projects: projects };
          if (projects.length >= 2) cachedProjectsEntry = state;
          return state;
        });

    var waitingChoice = false;
    entryPromise
      .then(function (state) {
        var projects = state.projects || [];
        if (projects.length >= 2) {
          trace.parse.projects = projects.map(function (p) {
            return { id: p.id, name: p.name, selected: p.selected };
          });
        }
        if (projects.length >= 2 && !requestedIds) {
          traceEvent(trace, 'projects:detected', { count: projects.length });
          var choicePayload = JSON.stringify({
            projects: projects.map(function (p) {
              return { id: p.id, name: p.name, selected: p.selected };
            })
          });
          if (bridge('onProjects', choicePayload)) {
            waitingChoice = true;
            trace.status = 'awaiting_choice';
            publishTrace(trace);
            if (button) button.textContent = '导入课表';
            return null;
          }
          // 桥不可用（如在外部浏览器运行）：默认解析首个项目（本科）
          traceEvent(trace, 'projects:fallbackDefault', { id: projects[0].id, name: projects[0].name });
          return fetchProjectsSequentially(state.entry, [projects[0]], trace);
        }
        if (projects.length >= 2 && requestedIds) {
          var targets = projects.filter(function (p) { return requestedIds.indexOf(p.id) >= 0; });
          if (!targets.length) targets = [projects[0]];
          traceEvent(trace, 'projects:selected', { ids: targets.map(function (p) { return p.id; }) });
          return fetchProjectsSequentially(state.entry, targets, trace);
        }
        return fetchProjectsSequentially(state.entry, [null], trace);
      })
      .then(function (result) {
        if (waitingChoice || !result) return;
        var parsed = result.parsed;
        var pkg = schedulePackage(result);
        var json = JSON.stringify(pkg);
        trace.status = 'success';
        traceEvent(trace, 'run:parsed', { courseCount: parsed.courses.length, totalWeeks: parsed.totalWeeks });
        publishTrace(trace);
        if (bridge('onSchedule', json)) {
          if (button) button.textContent = '已读取 ' + pkg.courses.length + ' 个时段';
          return;
        }
        // 读到了但交不回 App（桥失效）：把数据直接交到用户手里，别让人卡在「读完没反应」
        if (button) button.textContent = '读到了，请按提示操作';
        showPanel(
          '课表已读到 ' + pkg.courses.length + ' 个时段，但没能自动交回 App',
          '点下面的「复制课表数据」，回到 App 的导入页点「读取剪贴板」就能接着导入。\n'
            + '复制没反应时，可以长按下面的文本框全选再复制。',
          json
        );
      })
      .catch(function (error) {
        var reason = (error && error.message) || String(error);
        trace.status = 'error';
        trace.errorMessage = reason;
        trace.errorStack = (error && error.stack) ? String(error.stack).slice(0, 2000) : '';
        traceEvent(trace, 'run:error', { reason: reason });
        publishTrace(trace);
        if (button) button.textContent = '重新导入课表';
        // 桥可用就交给 App 弹原生提示，否则只能在网页上说明
        if (!bridge('onError', reason)) showPanel('没能读取课表', reason + '\n' + nextStep(reason));
      })
      .then(function () { if (button) button.disabled = false; });
  }

  /** 按失败原因给一句可操作的下一步，避免只甩一个错误名词。 */
  function nextStep(reason) {
    if (reason.indexOf('登录') >= 0 || reason.indexOf('学生或学期') >= 0) {
      return '请先在本页登录教务系统，登录后再点「导入课表」。';
    }
    if (reason.indexOf('课表数据') >= 0) {
      return '请先在教务系统里打开「学生课表 / 我的课表」页面，再点「导入课表」。';
    }
    if (reason.indexOf('请求失败') >= 0) {
      return '多半是登录已过期或校园网不稳定：重新登录教务系统后再试一次。';
    }
    return '可以重新登录教务系统、回到学生课表页后再试一次。';
  }

  function installButton() {
    if (!document.body || window.ZSJExamMode || window.ZSJAutoRefresh || window.ZSJHeadless) return;
    var existing = document.getElementById('zsj-export-btn');
    if (existing) { window.ZSJExport.__button = existing; return; }
    var button = document.createElement('button');
    button.id = 'zsj-export-btn';
    button.textContent = '导入课表';
    Object.assign(button.style, {
      position: 'fixed', zIndex: '2147483647', right: '18px', bottom: '22px', padding: '12px 18px',
      border: '0', borderRadius: '16px', color: '#fffdf7', background: '#17322d',
      boxShadow: '0 10px 26px rgba(0,0,0,.24)', fontSize: '15px', fontWeight: '700'
    });
    button.addEventListener('click', function () { run(); });
    document.body.appendChild(button);
    window.ZSJExport.__button = button;
  }

  window.ZSJExport = {
    __installed: true,
    run: run,
    requestExamData: requestExamData,
    requestScheduleData: requestScheduleData,
    prepareDefaultProject: prepareDefaultProject,
    installButton: installButton,
    captureSnapshot: capturePageSnapshot,
    __button: null,
    __lastTrace: null
  };
  installButton();
})();
