/* Общее поведение страниц сайта: переключение RU/EN по data-ru/data-en и выбор языка по bf_lang. */
(function () {
  var toggle = document.getElementById('langToggle');

  function applyLang(lang) {
    document.documentElement.lang = lang;
    try { localStorage.setItem('bf_lang', lang); } catch (_) { }
    document.querySelectorAll('[data-ru]').forEach(function (el) {
      el.textContent = el.getAttribute('data-' + lang);
    });
    if (toggle) toggle.textContent = lang === 'ru' ? 'EN' : 'RU';
    document.dispatchEvent(new CustomEvent('bf:langchange', { detail: lang }));
  }

  var sections = document.querySelectorAll('section.sec');
  if (sections.length) {
    var contents = document.createElement('nav');
    contents.id = 'contents';
    contents.className = 'legal-contents';
    contents.innerHTML = '<h2><span lang="ru">Содержание</span><span lang="en">Contents</span></h2>';
    sections[0].before(contents);
    sections.forEach(function (section, index) {
      section.id = 'section-' + (index + 1);
      var link = document.createElement('a');
      link.href = '#' + section.id;
      link.append(...section.querySelector('h2').cloneNode(true).childNodes);
      contents.append(link);
    });
  }
  document.querySelectorAll('section.sec, .steps .step').forEach(function (section) {
    var back = document.createElement('a');
    back.href = '#contents';
    back.innerHTML = '<span lang="ru">К оглавлению ↑</span><span lang="en">Back to contents ↑</span>';
    (section.querySelector('h2')?.parentElement || section).append(back);
  });

  var saved = null;
  try { saved = localStorage.getItem('bf_lang'); } catch (_) { }
  var detected = (navigator.language || '').indexOf('ru') === 0 ? 'ru' : 'en';

  if (toggle) {
    toggle.addEventListener('click', function () {
      applyLang(document.documentElement.lang === 'ru' ? 'en' : 'ru');
    });
  }
  window.bfLang = function () { return document.documentElement.lang === 'en' ? 'en' : 'ru'; };
  applyLang(saved === 'ru' || saved === 'en' ? saved : detected);
})();
