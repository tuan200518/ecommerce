// Đặt chủ đề TRƯỚC khi trang vẽ để không chớp sáng/tối khi tải lại. Là file riêng vì CSP chặn script viết thẳng trong HTML.
(function () {
  var mode = 'system';
  try {
    mode = localStorage.getItem('shop.theme') || 'system';
  } catch (e) {
    /* trình duyệt chặn storage */
  }
  var dark = mode === 'dark' || (mode !== 'light' && window.matchMedia('(prefers-color-scheme: dark)').matches);
  document.documentElement.dataset.theme = dark ? 'dark' : 'light';
})();
