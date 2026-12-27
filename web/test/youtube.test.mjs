import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

const html = readFileSync(new URL("../../app/src/main/assets/youtube.html", import.meta.url), "utf8");
const source = html.match(/<script>([\s\S]*?)<\/script>/)[1];

function embed(config, hidden = false) {
  const actions = [];
  let events, visibility;
  const page = {
    location: { origin: "https://dev.hndr.echomuse" },
    document: { hidden, addEventListener(name, fn) { if (name === "visibilitychange") visibility = fn; } },
    YT: {
      Player: function (id, opts) {
        assert.equal(id, "player");
        assert.equal(opts.playerVars.origin, page.location.origin);
        events = opts.events;
        return {
          loadPlaylist: list => actions.push(["list", list.list, list.index, list.startSeconds]),
          cuePlaylist: list => actions.push(["cue", list.list, list.index]),
          loadVideoById: video => actions.push(["video", video.videoId, video.startSeconds]),
          cueVideoById: video => actions.push(["cue", video.videoId]),
          pauseVideo: () => actions.push(["pause"]),
          getPlaylist: () => ["a", "b"],
          getPlaylistIndex: () => 1,
          getDuration: () => 70,
          getCurrentTime: () => 20,
          getPlayerState: () => 1,
          getIframe: () => ({ title: "Title" }),
        };
      },
    },
  };
  runInNewContext(source.replace("__SELECTION__", JSON.stringify(config)), page);
  page.onYouTubeIframeAPIReady();
  events.onReady();
  return { actions, page, events, visibility };
}

test("only the visible requested player may start, including playlist resume", () => {
  const config = { kind: "playlist", id: "PLexample", index: 1, seconds: 20, play: true };
  const { actions, page, events, visibility } = embed(config);
  assert.deepEqual(actions, [["list", "PLexample", 1, 20]]);
  assert.equal(page.snapshot().count, 2);
  assert.equal(page.snapshot().title, "Title");
  page.document.hidden = true;
  visibility();
  events.onStateChange({ data: 1 });
  assert.deepEqual(actions.slice(1), [["pause"], ["pause"]]);
  assert.deepEqual(embed(config, true).actions, []);
  assert.deepEqual(embed({ ...config, play: false }).actions, [["cue", "PLexample", 1]]);
});

test("reports autoplay restrictions and embed errors without retrying", () => {
  const config = { kind: "video", id: "aBc_1234-56", seconds: 0, play: true };
  const { actions, page, events } = embed(config);
  events.onAutoplayBlocked();
  assert.equal(page.snapshot().blocked, true);
  events.onStateChange({ data: 1 });
  assert.equal(page.snapshot().blocked, false);
  events.onError({ data: 153 });
  assert.equal(page.snapshot().error, 153);
  assert.deepEqual(actions, [["video", config.id, 0]]);
  assert.deepEqual(embed({ ...config, play: false }).actions, [["cue", config.id]]);
});
