const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')
const source = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/tv-player.js'), 'utf8')

function remote(options = {}) {
    const document = { body: {}, addEventListener(type, listener) { this[type] = listener } }
    const element = () => ({ style: {}, focus() { document.activeElement = this } })
    const movie = Object.assign(element(), {
        paused: true, currentTime: 5, duration: 22,
        play() { this.paused = false; this.onplaying() },
        pause() { this.paused = true; this.onpause() }
    }, options)
    const rate = Object.assign(element(), { value: '1.25' })
    const nodes = { movie, rate, failure: element(), start: element() }
    document.getElementById = id => nodes[id]
    vm.runInNewContext(source, { document })
    function key(keyCode, target = movie, repeat = false) {
        let consumed = false
        document.keydown({ target, keyCode, repeat, preventDefault() { consumed = true } })
        return consumed
    }
    return { ...nodes, key, document }
}

test('OK starts playback when autoplay is blocked and held keys cannot double-toggle', () => {
    const { movie, key, start } = remote()
    assert.equal(start.style.display, 'block')
    assert.equal(key(13), true)
    assert.equal(movie.paused, false)
    assert.equal(start.style.display, 'none')
    key(13, movie, true)
    assert.equal(movie.paused, false)
    key(10252)
    assert.equal(movie.paused, true)
})

test('dedicated remote keys, directional pad and seek limits', () => {
    const { movie, key } = remote()
    key(415)
    assert.equal(movie.paused, false)
    key(19)
    assert.equal(movie.paused, true)
    key(37)
    assert.equal(movie.currentTime, 0)
    key(39)
    key(417)
    key(417)
    assert.equal(movie.currentTime, 22)
    key(412)
    assert.equal(movie.currentTime, 12)
    movie.duration = NaN
    key(39)
    assert.equal(movie.currentTime, 12)
})

test('speed controls and native back navigation keep focus and key handling', () => {
    const { movie, key, rate, document } = remote()
    assert.equal(movie.playbackRate, 1.25)
    key(38)
    assert.equal(document.activeElement, rate)
    assert.equal(key(13, rate), false)
    assert.equal(key(10009), false)
    rate.value = '0.75'
    rate.onchange()
    assert.equal(movie.playbackRate, 0.75)
})

test('an old browser with no video support offers an external player', () => {
    const { failure } = remote({ play: undefined })
    assert.equal(failure.style.display, 'block')
})

test('failed media shows the fallback link and never shows a broken Play action', () => {
    const { movie, failure, start } = remote()
    movie.error = { code: 4 }
    movie.onerror()
    assert.equal(start.style.display, 'none')
    assert.equal(failure.style.display, 'block')
})
