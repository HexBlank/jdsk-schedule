// 仅读取已登录教务的学籍页面中的姓名和学号。
async function (page) {
  'use strict';
  if (location.href !== page) return null;
  var url = new URL(page);
  url.pathname = url.pathname.split('/eams/')[0] + '/eams/stdDetail.action';
  url.search = '';
  url.hash = '';
  var response = await fetch(url, {credentials: 'same-origin', cache: 'no-store'});
  var actual = new URL(response.url);
  if (!response.ok || actual.origin !== url.origin || actual.pathname !== url.pathname) return null;
  var doc = new DOMParser().parseFromString(await response.text(), 'text/html');

  function readLabel(label) {
    var cells = Array.from(doc.querySelectorAll('td,th'));
    var cell = cells.find(function (item) { return item.textContent.trim().replace(/[：:]$/, '') === label; });
    return cell && cell.nextElementSibling ? cell.nextElementSibling.textContent.trim() : '';
  }

  var name = readLabel('姓名');
  var number = readLabel('学号');
  if (!name || name.length > 60 || !/^[A-Za-z0-9-]{3,40}$/.test(number)) return null;
  return {name: name, number: number};
}
