// Some TV browsers only pass numeric remote codes. Keep the native controls and ES5 syntax.
(function () {
    var video = document.getElementById('movie');
    var speed = document.getElementById('rate');
    var start = document.getElementById('start');
    var failure = document.getElementById('failure');
    if (!video || typeof video.play !== 'function') {
        failure.style.display = 'block';
        return;
    }

    function setRate() {
        try {
            video.defaultPlaybackRate = video.playbackRate = Number(speed.value);
        } catch (ignored) {
            speed.value = '1.0';
            video.playbackRate = 1;
        }
    }
    function showStart() {
        if (!video.error && video.paused) start.style.display = 'block';
    }
    function play() {
        try {
            var result = video.play();
            if (result && result.then) result.then(null, showStart);
        } catch (ignored) {
            showStart();
        }
    }
    function showError() {
        start.style.display = 'none';
        failure.style.display = 'block';
    }
    function seek(seconds) {
        if (!isFinite(video.duration) || video.duration <= 0) return;
        try {
            video.currentTime = Math.max(0, Math.min(video.duration, video.currentTime + seconds));
        } catch (ignored) { /* A seek may be unavailable until the first frame. */ }
    }
    speed.onchange = video.onloadedmetadata = setRate;
    speed.onfocus = speed.onmousemove = video.onpause = function () { speed.style.opacity = 1; };
    speed.onblur = function () { if (!video.paused) speed.style.opacity = 0; };
    video.onplaying = function () {
        start.style.display = failure.style.display = 'none';
        if (document.activeElement !== speed) speed.style.opacity = 0;
    };
    video.onerror = showError;
    start.onclick = function () { video.focus(); play(); };
    document.addEventListener('keydown', function (event) {
        if (event.defaultPrevented || event.altKey || event.metaKey || event.ctrlKey) return;
        if (event.target !== video && event.target !== document.body) return;
        switch (event.keyCode || event.which) {
            case 13: case 23: case 32: case 85: case 179: case 10252:
                if (!event.repeat) { if (video.paused) play(); else video.pause(); }
                break;
            case 126: case 415: play(); break;
            case 127: case 19: video.pause(); break;
            case 37: case 412: seek(-10); break;
            case 39: case 417: seek(10); break;
            case 38: speed.focus(); break;
            default: return;
        }
        event.preventDefault();
    }, false);
    setRate();
    if (video.error) showError();
    else if (video.paused) showStart();
}());
