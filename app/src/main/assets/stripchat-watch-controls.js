(function () {
    if (!/(^|\.)stripchat\.com$/i.test(location.hostname)) return;
    if (window.__javStripchatWatchControls) return window.__javStripchatWatchControls();
    var lastUrl = '';
    var watchId = 'jav-stripchat-watch-button';
    var privacyId = 'jav-stripchat-watch-privacy-button';
    function isModelPage() {
        var name = location.pathname.replace(/^\/+|\/+$/g, '').toLowerCase();
        return !!name && name.indexOf('/') === -1 &&
            ['login', 'signup', 'favorites', 'models', 'search', 'category', 'tags', 'live'].indexOf(name) === -1;
    }
    function createButton(id, top, click) {
        var button = document.createElement('button');
        button.id = id;
        button.type = 'button';
        button.style.cssText = 'position:fixed;right:12px;top:' + top + 'px;z-index:2147483647;' +
            'border:1px solid rgba(244,143,177,.48);border-radius:999px;padding:8px 14px;' +
            'font:700 13px sans-serif;color:#FFF5F8;background:rgba(37,28,35,.92);' +
            'backdrop-filter:blur(8px);box-shadow:0 3px 12px rgba(0,0,0,.45);pointer-events:auto;';
        button.onclick = function (event) {
            event.preventDefault(); event.stopPropagation();
            try { click(); } catch (_) {}
            refresh();
        };
        document.body.appendChild(button);
        return button;
    }
    function refresh() {
        if (!document.body) return 'waiting-for-body';
        if (!isModelPage()) {
            [watchId, privacyId].forEach(function (id) {
                var node = document.getElementById(id); if (node) node.remove();
            });
            return 'not-model-page';
        }
        var panelOpen = !!document.getElementById('jav-internal-player-panel');
        if (panelOpen && location.href === lastUrl) {
            var existingWatch = document.getElementById(watchId);
            var existingPrivacy = document.getElementById(privacyId);
            if (existingWatch) existingWatch.style.setProperty('display', 'none', 'important');
            if (existingPrivacy) existingPrivacy.style.setProperty('display', 'none', 'important');
            return 'watch-controls-hidden';
        }
        var watch = document.getElementById(watchId) || createButton(watchId, 92, function () {
            if (Android.isStripchatWatchSessionActive(location.href)) Android.stopStripchatWatchSession();
            else Android.beginStripchatWatchSession(location.href);
        });
        var privacy = document.getElementById(privacyId) || createButton(privacyId, 136, function () {
            Android.enterStripchatPrivacyMode();
        });
        privacy.textContent = '◼ 隱私';
        privacy.style.color = '#F8BBD0';
        var active = false, recording = false;
        try {
            active = Android.isStripchatWatchSessionActive(location.href);
            recording = Android.isStripchatStreamRecording() || Android.isStripchatRecording();
            watch.textContent = Android.getStripchatWatchStateLabel(location.href);
        } catch (_) { watch.textContent = active ? '◌ 正在確認直播狀態' : '◎ 監錄'; }
        if (active) {
            watch.style.background = recording ? 'rgba(216,74,103,.94)' : 'rgba(204,118,72,.92)';
            watch.style.borderColor = recording ? 'rgba(255,198,212,.68)' : 'rgba(255,214,186,.65)';
        } else {
            watch.style.background = 'rgba(37,28,35,.92)';
            watch.style.borderColor = 'rgba(244,143,177,.48)';
        }
        var display = panelOpen ? 'none' : 'block';
        watch.style.setProperty('display', display, 'important');
        privacy.style.setProperty('display', display, 'important');
        if (location.href !== lastUrl) {
            lastUrl = location.href;
            try { Android.onStripchatLocationChanged(lastUrl); } catch (_) {}
        }
        return 'watch-controls-ready';
    }
    window.__javStripchatWatchControls = refresh;
    window.__javRefreshStripchatWatchUi = refresh;
    // The site can replace body children during SPA navigation. Remount without
    // depending on a load event, and keep native watch labels current.
    setInterval(refresh, 2000);
    document.addEventListener('DOMContentLoaded', refresh, {once: true});
    return refresh();
})();
