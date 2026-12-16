// 使用教务 WebView 的登录会话请求表单和查询结果，分离页面展示与数据读取。
async function (page, query, report, prepareProject) {
  'use strict';
  if (location.href !== page) return {error: 'page_changed'};
  if (query && !query.campus) return {error: 'campus_required'};

  var home = new URL(page);
  var scope = home.pathname.match(/^(.*?\/eams)(?:\/|$)/);
  if (!scope) return {error: 'form_action'};
  var formPath = '/classroom/apply/free.action';
  var resultsPath = '/classroom/apply/free!search.action';
  var formUrl = new URL(home.origin + scope[1] + formPath);
  var resultsUrl = new URL(home.origin + scope[1] + resultsPath);
  var parser = new DOMParser();

  function sameEndpoint(left, right) {
    return left.origin === right.origin && left.pathname === right.pathname && !left.username && !left.password;
  }

  function submittedUrl(form) {
    var action = form.getAttribute('action');
    if (!action || form.method.toLowerCase() !== 'post') throw {error: 'form_action'};
    var target = new URL(action, formUrl);
    if (sameEndpoint(target, resultsUrl)) return target;
    // 学校表单可能写原始相对路径。校验固定教务地址后，仍用当前 WebVPN 代理范围提交。
    if ((target.origin === home.origin || target.origin === 'https://jw.hstc.edu.cn') &&
        target.pathname === '/eams' + resultsPath && !target.username && !target.password) {
      resultsUrl.search = target.search;
      return resultsUrl;
    }
    throw {error: 'form_action'};
  }

  async function request(url, body, phase) {
    if (location.href !== page) throw {error: 'page_changed'};
    var options = {
      credentials: 'same-origin', cache: 'no-store', redirect: 'manual',
      headers: {'X-Requested-With': 'XMLHttpRequest'}
    };
    if (body) {
      options.method = 'POST';
      options.headers['Content-Type'] = 'application/x-www-form-urlencoded; charset=UTF-8';
      options.body = body.toString();
    }
    var response;
    try {
      response = await fetch(url, options);
    } catch (_) {
      throw {error: 'network', stage: body ? 'results' : 'form'};
    }
    report(phase, response.status);
    if (response.type === 'opaqueredirect' || response.status === 401 || response.status === 403) {
      throw {error: 'session', stage: body ? 'results' : 'form'};
    }
    return response;
  }

  async function documentFrom(response, url, stage) {
    if (response.status === 429) throw {error: 'busy'};
    if (!response.ok) throw {error: 'http', stage: stage, status: response.status};
    if (!sameEndpoint(new URL(response.url), url)) throw {error: 'session', stage: stage};
    var html = await response.text();
    if (html.includes('请不要过快点击')) throw {error: 'busy'};
    var doc = parser.parseFromString(html, 'text/html');
    if (doc.querySelector('input[type="password"]')) throw {error: 'session', stage: stage};
    return doc;
  }

  function readOptions(select) {
    return Array.from(select.options).filter(function (item) { return item.value; }).map(function (item) {
      return {id: item.value, label: item.textContent.trim()};
    });
  }

  function readPage(table) {
    var headers = Array.from(table.querySelectorAll('thead th'), function (column) { return column.textContent.trim(); });
    var columns = ['名称', '校区', '教学楼', '教室设备配置', '容量'].map(function (header) { return headers.indexOf(header); });
    var floorColumn = headers.findIndex(function (header) { return header === '楼层' || header === '所在楼层'; });
    if (columns.includes(-1)) throw {error: 'result_layout'};
    return Array.from(table.querySelectorAll('tbody tr')).filter(function (row) {
      return row.cells.length === headers.length;
    }).map(function (row) {
      var values = columns.map(function (index) { return row.cells[index].textContent.trim(); });
      return {name: values[0], campus: values[1], building: values[2], type: values[3],
        seats: /^\d+$/.test(values[4]) ? Number(values[4]) : null,
        floor: floorColumn === -1 ? '' : row.cells[floorColumn].textContent.trim()};
    });
  }

  try {
    report('requesting_form');
    var response = await request(formUrl, null, 'form_status');
    var errorPage = response.status === 500 ? await response.text() : '';
    if (/\bEamsException\b/.test(errorPage) && /\bproject not selected\b/i.test(errorPage)) {
      report('project_missing');
      var prepared = await Promise.resolve().then(prepareProject).catch(function () { return false; });
      if (!prepared) throw {error: 'project_unavailable'};
      report('project_ready');
      await new Promise(function (resume) { setTimeout(resume, 3000); });
      response = await request(formUrl, null, 'form_status');
    } else if ([500, 502, 503, 504].includes(response.status)) {
      report('retrying_form');
      await new Promise(function (resume) { setTimeout(resume, 1500); });
      response = await request(formUrl, null, 'form_status');
    }
    var doc = await documentFrom(response, formUrl, 'form');
    var form = doc.forms.namedItem('actionForm');
    if (!form) throw {error: 'form_fields'};
    var action = submittedUrl(form);

    report('reading_options');
    var fields = form.elements;
    var filters = {campus: 'classroom.campus.id', building: 'classroom.building.id', type: 'classroom.type.id'};
    var choices = {};
    var filterChanged = false;
    Object.keys(filters).forEach(function (key) {
      var select = fields.namedItem(filters[key]);
      if (!select || !select.options) throw {error: 'form_fields'};
      choices[key] = readOptions(select);
      if (!query) return;
      var choice = query[key] || '';
      if (choice && !choices[key].some(function (option) { return option.id === choice; })) filterChanged = true;
      else select.value = choice;
    });
    if (!choices.campus.length) throw {error: 'campus_unavailable'};
    if (!query) return {choices: choices};
    if (filterChanged) return {error: 'filter_changed', choices: choices};

    var body = new URLSearchParams(new FormData(form));
    if (body.getAll(filters.campus).length !== 1 || body.get(filters.campus) !== query.campus) throw {error: 'campus_required'};
    var time = {'cycleTime.dateBegin': query.date, 'cycleTime.dateEnd': query.date, timeBegin: query.start, timeEnd: query.end};
    Object.keys(time).forEach(function (key) {
      if (!fields.namedItem(key)) throw {error: 'form_fields'};
      body.set(key, time[key]);
    });
    body.set('pageSize', '1000');

    var rows = [];
    for (var count = 1; count <= 10; count += 1) {
      report(count === 1 ? 'requesting_results' : 'next_page');
      body.set('pageNo', String(count));
      var result = await request(action, body, 'results_status');
      var resultDoc = await documentFrom(result, action, 'results');
      var area = resultDoc.getElementById('freeRoomList') || resultDoc.body;
      var table = area.querySelector('table.gridtable');
      if (!table) {
        if (count === 1 && area && /没有任何记录|没有查询到|没有查询结果|暂无记录/.test(area.textContent)) {
          return {rooms: [], choices: choices};
        }
        throw {error: 'result_layout'};
      }
      var formerCount = rows.length;
      rows = rows.concat(readPage(table));
      var input = area.querySelector('input[title*=" of "]');
      var range = input && input.title.match(/(\d+)\s*-\s*(\d+)\s+of\s+(\d+)/);
      if (range) {
        if (Number(range[2]) !== rows.length || (rows.length > 0 && Number(range[1]) !== formerCount + 1)) {
          throw {error: 'pagination'};
        }
        if (rows.length === Number(range[3])) return {rooms: rows, choices: choices};
      }
      var next = Array.from(area.querySelectorAll('a')).some(function (link) { return link.textContent.includes('后页'); });
      if (!next) {
        if (range) throw {error: 'pagination'};
        return {rooms: rows, choices: choices};
      }
      if (!range) throw {error: 'pagination'};
      await new Promise(function (resume) { setTimeout(resume, 3000); });
    }
    return {error: 'pagination'};
  } catch (error) { return error && error.error ? error : {error: 'script'}; }
}
