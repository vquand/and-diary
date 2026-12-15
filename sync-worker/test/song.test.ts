import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { describe, it } from "node:test";
import { fileURLToPath } from "node:url";
import { gunzipSync } from "node:zlib";
// @ts-expect-error: plain JS modules served as-is to browsers, no type declarations.
import { cleanLyrics, hanCount, parseConvert, parseLrclib, parseNeteaseLyric, searchSongs, songDocument, toSimplified } from "../web/song.js";
import { neteaseSearch, parseNeteaseSearch } from "../src/netease.ts";
// @ts-expect-error: as above.
import { parseSettings } from "../web/settings.js";

const convertGz = readFileSync(fileURLToPath(import.meta.url).replace(/sync-worker\/test\/[^/]+$/, "assets/hanzi/convert.txt.gz"));

// The same cases as the app's SongPracticeTests, so the browser port cannot drift from it.
describe("song port", () => {
  it("drops timestamps, credits and lines without Han", () => {
    const text = "编曲 Music Arr：某人\n吉他 Guitar:方杨\n[00:12.34]一曲定重樓\n[01:02]一眼  半生籌\n\nOh yeah";
    assert.deepEqual(cleanLyrics(text), ["一曲定重樓", "一眼 半生籌"]);
  });

  it("keeps duet and dialogue lines", () => {
    const text = [
      "作词：某人", "编曲 Music Arr：某人", "Producer: 某人", "Composed by: 张三", "Mixed by：李四", "男：雪侵染万千", "女声：拂尘情",
      "我说：爱你", "心弦：为你而动", "回忆录：翻到最后一页", "曲终人散：只剩我", "Baby：我爱你",
      "12:30 我还在等你", "一　曲",
    ].join("\n");
    assert.deepEqual(cleanLyrics(text), [
      "雪侵染万千", "拂尘情", "我说：爱你", "心弦：为你而动", "回忆录：翻到最后一页",
      "曲终人散：只剩我", "Baby：我爱你", "12:30 我还在等你", "一 曲",
    ]);
  });

  it("falls back to synced lyrics and drops duplicates", () => {
    const hits = parseLrclib([
      { id: 1, trackName: "壁上观", artistName: "A", plainLyrics: "雪侵染万千\n拂尘情", syncedLyrics: null },
      { id: 2, trackName: "壁上观", artistName: "A", plainLyrics: "雪侵染万千\n拂尘情", syncedLyrics: null },
      { id: 3, trackName: "难解", artistName: "B", plainLyrics: null, syncedLyrics: "[00:01.00]难解\n[00:02.00]la la" },
      { id: 4, trackName: "Instrumental", artistName: "C", plainLyrics: "", syncedLyrics: "" },
    ]);
    assert.deepEqual(hits.map((h: { id: number }) => h.id), [1, 3]);
    assert.deepEqual(hits[1].lines, ["难解"]);
  });

  it("converts to simplified by phrase, and fixes only strays in simplified text", () => {
    const table = parseConvert(gunzipSync(readFileSync(fileURLToPath(import.meta.url).replace(/sync-worker\/test\/[^/]+$/, "assets/hanzi/convert.txt.gz"))).toString("utf8"));
    assert.deepEqual(toSimplified(["我們後來"], table), ["我们后来"]);
    assert.deepEqual(toSimplified(["頭髮"], table), ["头发"]);
    assert.deepEqual(toSimplified(["我们后来说"], table), ["我们后来说"]);
  });

  it("counts Han characters as the app does", () => {
    assert.equal(hanCount(["一眼 半生籌", "Baby：我爱你"]), 8);
  });

  it("reads the tablet's settings with its defaults", () => {
    const defaults = parseSettings(null);
    assert.equal(defaults.plugin_song, false);
    assert.equal(defaults.plugin_hanzi, true);
    assert.equal(defaults.toolbar, "icon_only");
    const s = parseSettings("theme=dark\ntoolbar=bogus\nplugin_song=true\nplugin_hanzi=0\n");
    assert.equal(s.theme, "dark");
    assert.equal(s.toolbar, "icon_only");
    assert.equal(s.plugin_song, true);
    assert.equal(s.plugin_hanzi, false);
  });

  it("writes the .song.json SongDocument.fromJson reads, with orig only when converted", async () => {
    globalThis.fetch = async () => new Response(new Uint8Array(convertGz));
    const trad = await songDocument({ id: 7, title: "t", artist: "a", lines: ["頭髮", "我們"], source: "lrclib:7" });
    assert.deepEqual(trad, { v: 1, title: "t", artist: "a", source: "lrclib:7", lines: ["头发", "我们"], orig: ["頭髮", "我們"], ink: [] });
    const simp = await songDocument({ id: 8, title: "t", artist: "", lines: ["头发"], source: "netease:8" });
    assert.equal("orig" in simp, false);
    assert.deepEqual(simp.lines, ["头发"]);
  });

  it("reads NetEase search results, abroad and errors as no hits", () => {
    const songs = parseNeteaseSearch({ code: 200, result: { songs: [
      { id: 3384325017, name: "尘念（十年生死两茫茫）", artists: [{ id: 1, name: "大川" }] },
      { id: 3402918239, name: "尘念", artists: [{ name: "秋秋" }, { name: "陈予恩" }] },
      { id: 0, name: "broken" },
      { id: 5, name: "No artists" },
    ] } });
    assert.deepEqual(songs.map((s) => s.id), [3384325017, 3402918239, 5]);
    assert.deepEqual(songs.map((s) => s.artist), ["大川", "秋秋, 陈予恩", ""]);
    assert.deepEqual(parseNeteaseSearch({ result: "9f2a0c...", code: 200, abroad: true }), []);
    assert.deepEqual(parseNeteaseSearch({ code: -460, message: "Cheating" }), []);
    assert.deepEqual(parseNeteaseSearch({ result: { songCount: 0 }, code: 200 }), []);
  });

  it("cleans NetEase lyrics as the app does", () => {
    const lyric = [
      "[ti:尘念]", "[by:某人]", '{"t":0,"c":[{"tx":"作词: "},{"tx":"某人"}]}', '{"t":1000,"c":[{"tx":"作曲: "},{"tx":"某人"}]}',
      "[00:12.345]十年生死两茫茫", "[00:15.10][01:15.10]不思量 自难忘", "[01:30.00]ཁྱེད་རང་གི་སེམས་", "[02:32.70]བཀྲ་ཤིས་བདེ་ལེགས།",
      "[02:40.00]{尾声} 尘念", "[02:50.00]纯音乐的梦",
    ].join("\n");
    assert.deepEqual(parseNeteaseLyric(lyric), ["十年生死两茫茫", "不思量 自难忘", "{尾声} 尘念", "纯音乐的梦"]);
    assert.deepEqual(parseNeteaseLyric("[00:01.00]纯音乐，请欣赏"), []);
  });

  it("asks NetEase for the lyrics of its top hits and drops the empty ones", async () => {
    const asked: string[] = [];
    const hits = await neteaseSearch(" 不渡 ", async (url) => {
      asked.push(url);
      if (url.includes("/search/get")) return Response.json({ code: 200, result: { songs: [{ id: 1, name: "不渡", artists: [{ name: "大川" }] }, { id: 2, name: "x" }] } });
      if (url.endsWith("id=1")) return Response.json({ lrc: { lyric: "[00:01.00]不渡" } });
      return new Response("down", { status: 500 });
    });
    assert.ok(asked[0].endsWith(`s=${encodeURIComponent("不渡")}`));
    assert.deepEqual(hits, [{ id: 1, title: "不渡", artist: "大川", lyric: "[00:01.00]不渡" }]);
  });

  it("falls back to NetEase only when LRCLIB has nothing, and keeps an LRCLIB failure without NetEase hits", async () => {
    const serve = (lrclib: Response | null, netease: Response | null) => {
      const asked: string[] = [];
      globalThis.fetch = async (url: string | URL | Request) => {
        const u = String(url);
        asked.push(u.includes("lrclib") ? "lrclib" : "netease");
        const res = u.includes("lrclib") ? lrclib : netease;
        if (!res) throw new TypeError("network down");
        return res.clone();
      };
      return asked;
    };
    const lrcHit = [{ id: 1, trackName: "a", artistName: "b", plainLyrics: "雪侵染万千" }];
    const neHits = Response.json({ hits: [{ id: 9, title: "不渡", artist: "大川", lyric: "[00:01.00]不渡" }] });
    let asked = serve(Response.json(lrcHit), neHits);
    assert.equal((await searchSongs("x")).hits[0].source, "lrclib:1");
    assert.deepEqual(asked, ["lrclib"]);
    asked = serve(Response.json([]), neHits);
    const found = await searchSongs("不渡");
    assert.deepEqual([found.netease, found.hits[0].source, found.hits[0].lines], [true, "netease:9", ["不渡"]]);
    serve(null, neHits);
    assert.equal((await searchSongs("不渡")).hits.length, 1);
    serve(null, Response.json({ hits: [] }));
    await assert.rejects(searchSongs("不渡"));
    serve(Response.json([]), null);
    assert.deepEqual((await searchSongs("不渡")).hits, []);
  });
});
