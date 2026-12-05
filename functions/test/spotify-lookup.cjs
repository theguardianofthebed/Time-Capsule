const assert = require("node:assert/strict");
const {test} = require("node:test");
const {createLookup} = require("../spotify-lookup");

const id = "0123456789ABCDEFGHIJKL";
const link = "https://open.spotify.com/track/" + id;
const cover = "https://i.scdn.co/image/album";
const result = {
  id,
  name: "Example",
  artists: [{name: "Artist 1"}, {name: "Artist 2"}],
  album: {images: [{url: cover}]},
};

// Exercise the production HTTP handler using only in-memory test doubles.
function fixture(track = result, status = 200) {
  const calls = [];
  const handler = createLookup({
    env: {SPOTIFY_CLIENT_ID: "test", SPOTIFY_CLIENT_SECRET: "test"},
    async verifyIdToken(token) {
      if (token !== "signed-in") throw new Error("Unknown fixture token");
    },
    async fetch(url, options) {
      calls.push(url);
      if (url === "https://accounts.spotify.com/api/token") {
        assert.equal(options.body, "grant_type=client_credentials");
        return {ok: true, json: async () => ({access_token: "test", expires_in: 3600})};
      }
      assert.equal(url, "https://api.spotify.com/v1/tracks/" + id);
      assert.equal(options.headers.Authorization, "Bearer test");
      return {status, ok: status === 200, json: async () => track};
    },
  });
  async function request(url = link, token = "Bearer signed-in", method = "GET") {
    const req = {method, query: {url}, get: () => token};
    const res = {
      set() {},
      status(code) { this.code = code; return this; },
      json(value) { this.value = value; return this; },
    };
    await handler(req, res);
    return res;
  }
  return {calls, request};
}

test("returns the authenticated track details for share and localized links", async () => {
  const {request, calls} = fixture();
  for (const url of [link + "?si=example", link.replace("/track/", "/intl-kr/track/")]) {
    const {code, value} = await request(url);
    assert.equal(code, 200);
    assert.deepEqual(value, {id, name: "Example", artistNames: ["Artist 1", "Artist 2"], artworkUrl: cover});
  }
  assert.equal(calls.filter(url => url.endsWith("/api/token")).length, 1);
});

test("ignores unavailable covers and external artwork hosts", async () => {
  for (const images of [[], [{url: "https://example.org/image/album"}]]) {
    const {request} = fixture({...result, album: {images}});
    const {code, value} = await request();
    assert.equal(code, 200);
    assert.equal(value.artworkUrl, null);
  }
});

test("rejects missing or invalid Firebase ID tokens before contacting Spotify", async () => {
  const {request, calls} = fixture();
  for (const token of ["", "Bearer expired"]) {
    assert.equal((await request(link, token)).code, 401);
  }
  assert.deepEqual(calls, []);
});

test("only accepts GET requests with Spotify track links", async () => {
  const {request, calls} = fixture();
  assert.equal((await request(link, "Bearer signed-in", "POST")).code, 405);
  for (const url of [link + "/extra", link.replace("https:", "http:"), "https://example.org/track/" + id]) {
    assert.equal((await request(url)).code, 400);
  }
  assert.deepEqual(calls, []);
});

test("distinguishes unavailable tracks from upstream failures", async () => {
  for (const [status, expected] of [[404, 404], [429, 502], [503, 502]]) {
    const {request} = fixture(null, status);
    assert.equal((await request()).code, expected);
  }
});

test("rejects incomplete or mismatched track responses", async () => {
  for (const track of [{...result, id: "other"}, {...result, artists: []}, {...result, name: ""}]) {
    const {request} = fixture(track);
    assert.equal((await request()).code, 502);
  }
});
