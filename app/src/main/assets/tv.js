(function () {
  var held = false;
  function focusControl(node) {
    if (!node) return;
    node.focus();
    if (node.scrollIntoView) node.scrollIntoView({block:'nearest',inline:'nearest'});
  }
  var word = document.getElementById('q'), dictionary = document.getElementById('dsw');
  if (typeof window !== 'undefined') {
    var lastControl = '';
    try { lastControl = sessionStorage.getItem('tvHomeFocus') || ''; } catch (_) {}
    document.addEventListener('focusin', function (e) {
      var node = e.target;
      if (!node.closest || node.closest('#sheet,.sug,.dcard')) return;
      var group = node.closest('#apps,#dock,nav,.secT');
      if (group) {
        var index = Array.prototype.indexOf.call(group.querySelectorAll('a'),node);
        lastControl = (group.id || (group.tagName === 'NAV' ? 'nav' : 'choose')) + ':' + index;
      } else if (node === word || node === dictionary || node.id === 'wxOpen') lastControl = node.id;
      else return;
      try { sessionStorage.setItem('tvHomeFocus',lastControl); } catch (_) {}
    });
    window.restoreTvFocus = function () {
      if (document.querySelector('#sheet.on')) return;
      function valid(node) {
        return node && node.matches('a[href],button,input') && !node.disabled &&
          !node.classList.contains('off') && node.offsetWidth && node.offsetHeight;
      }
      if (valid(document.activeElement)) return;
      var parts = lastControl.split(':');
      var groups = {apps:'#apps a',dock:'#dock a',nav:'nav a',choose:'.secT a'};
      var target = groups[parts[0]] ? document.querySelectorAll(groups[parts[0]])[Number(parts[1])] :
        document.getElementById(lastControl);
      if (!valid(target)) target = document.querySelector('#apps a') || word;
      if (target === word) word.readOnly = true;
      if (valid(target)) focusControl(target);
    };
    window.addEventListener('pageshow', function (event) {
      if (event.persisted) window.restoreTvFocus();
    });
  }
  function editWord() {
    if (!word) return;
    word.blur();
    word.readOnly = false;
    word.focus();
  }
  if (word) {
    word.readOnly = true;
    word.addEventListener('blur', function () { word.readOnly = true; });
    word.addEventListener('click', function () { if (word.readOnly) editWord(); });
  }
  if (dictionary) dictionary.addEventListener('click', function () { focusControl(word); });
  var weather = document.getElementById('wxOpen'), sheet = document.getElementById('sheet');
  if (weather && sheet) {
    weather.addEventListener('click', function () { focusControl(document.getElementById('city')); });
    var close = document.createElement('button');
    close.type = 'button'; close.className = 'btn tv-close'; close.textContent = 'Close';
    close.addEventListener('click', function () { sheet.classList.remove('on'); focusControl(weather); });
    sheet.querySelector('.card').appendChild(close);
  }
  document.addEventListener('keyup', function (event) {
    if (held && event.key === 'Enter') { event.preventDefault(); held = false; }
  });
  document.addEventListener('keydown', function (event) {
    var key = event.key || ({19:'ArrowUp',20:'ArrowDown',21:'ArrowLeft',22:'ArrowRight',23:'Enter',37:'ArrowLeft',38:'ArrowUp',39:'ArrowRight',40:'ArrowDown',13:'Enter'}[event.keyCode]) || '', current = document.activeElement;
    if (key === 'Enter' && current === word && word && word.readOnly) {
      event.preventDefault();
      if (!event.repeat) editWord();
      return;
    }
    if (key === 'Enter' && event.repeat && current && current.getAttribute('data-u')) {
      event.preventDefault();
      if (!held) { held = true; location.href = 'lite://home-options?u=' + encodeURIComponent(current.getAttribute('data-u')); }
      return;
    }
    if (key === 'Escape' || key === 'BrowserBack') {
      var sheet = document.getElementById('sheet');
      if (sheet && sheet.classList.contains('on')) { sheet.classList.remove('on'); focusControl(weather); event.preventDefault(); }
      return;
    }
    if (['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown'].indexOf(key) < 0) return;
    var modal = document.querySelector('#sheet.on');
    if (!modal && current === dictionary && (key === 'ArrowLeft' || key === 'ArrowRight')) {
      event.preventDefault(); focusControl(word); return;
    }
    if (current && current.tagName === 'INPUT' && !current.readOnly && (key === 'ArrowLeft' || key === 'ArrowRight')) {
      var start = current.selectionStart, end = current.selectionEnd, length = (current.value || '').length;
      // Keep editing within text; at an edge let the remote leave the field.
      if (start == null || end == null || start !== end ||
          (key === 'ArrowLeft' && start > 0) || (key === 'ArrowRight' && end < length)) return;
      if (!modal && current === word && key === 'ArrowRight') {
        event.preventDefault(); focusControl(dictionary); return;
      }
    }
    var nodes = (modal || document).querySelectorAll('a[href],button,input');
    var source = current && current.getBoundingClientRect ? current.getBoundingClientRect() : {left:0,top:0,width:0,height:0};
    var sx = source.left + source.width / 2, sy = source.top + source.height / 2;
    var best = null, score = Infinity;
    for (var i = 0; i < nodes.length; i++) {
      var node = nodes[i];
      if (node === current || node.disabled || node.classList.contains('off') || !node.offsetWidth || !node.offsetHeight) continue;
      var r = node.getBoundingClientRect(), dx = r.left + r.width / 2 - sx, dy = r.top + r.height / 2 - sy;
      var primary = key === 'ArrowRight' ? dx : key === 'ArrowLeft' ? -dx : key === 'ArrowDown' ? dy : -dy;
      var secondary = key === 'ArrowLeft' || key === 'ArrowRight' ? Math.abs(dy) : Math.abs(dx);
      if (primary <= 1) continue;
      var distance = primary + secondary * 3;
      if (distance < score) { score = distance; best = node; }
    }
    if (best) { event.preventDefault(); focusControl(best); }
  });
})();
