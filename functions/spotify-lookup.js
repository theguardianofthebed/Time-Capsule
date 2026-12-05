/**
 * Accepts a canonical HTTPS Spotify share link, including localized links.
 * @param {string} value Link from the composer.
 * @return {?string} The base62 track identifier.
 */
function getTrackId(value) {
  if (typeof value !== "string") return null;
  try {
    const url = new URL(value);
    if (url.origin !== "https://open.spotify.com" ||
        url.username || url.password) return null;
    const path = /^\/(?:intl-[a-z]{2}\/)?track\/([A-Za-z0-9]{22})\/?$/;
    const match = path.exec(url.pathname);
    return match ? match[1] : null;
  } catch {
    return null;
  }
}

/**
 * Selects only a Spotify CDN cover image suitable for displaying to recipients.
 * @param {object} track Parsed Spotify response.
 * @return {?string} Optional artwork URL.
 */
function getArtworkUrl(track) {
  const images = track.album && track.album.images;
  if (!Array.isArray(images)) return null;
  for (const image of images) {
    const url = image && image.url;
    if (typeof url === "string" && url.length <= 2048 &&
        /^https:\/\/i\.scdn\.co\/[^?#/].*/.test(url)) return url;
  }
  return null;
}

/**
 * Builds an authenticated HTTP handler and caches the app's Spotify token.
 * @param {object} services Runtime authentication, HTTP and environment.
 * @return {Function} Express-compatible handler used by the Firebase export.
 */
function createLookup({verifyIdToken, fetch, env}) {
  let cachedToken = null;
  let expiresAt = 0;

  /**
   * Requests a Spotify client-credentials token, reusing it until near expiry.
   * @return {Promise<string>} Access token used only for the fixed Spotify API.
   */
  async function getAccessToken() {
    if (cachedToken && Date.now() < expiresAt) return cachedToken;
    const credentials = env.SPOTIFY_CLIENT_ID + ":" + env.SPOTIFY_CLIENT_SECRET;
    const res = await fetch("https://accounts.spotify.com/api/token", {
      method: "POST",
      headers: {
        "Authorization": "Basic " + Buffer.from(credentials).toString("base64"),
        "Content-Type": "application/x-www-form-urlencoded",
      },
      body: "grant_type=client_credentials",
      signal: global.AbortSignal.timeout(5000),
    });
    if (!res.ok) throw new Error("Spotify token request failed");
    const data = await res.json();
    if (!data.access_token) throw new Error("Missing Spotify access token");
    cachedToken = data.access_token;
    expiresAt = Date.now() + Math.max(0, data.expires_in - 60) * 1000;
    return cachedToken;
  }

  return async (req, res) => {
    res.set("Cache-Control", "no-store");
    if (req.method !== "GET") {
      res.set("Allow", "GET");
      return res.status(405).json({error: "Method not allowed."});
    }
    const bearer = /^Bearer ([^\s]+)$/i.exec(req.get("Authorization") || "");
    if (!bearer) return res.status(401).json({error: "Sign in again."});
    try {
      await verifyIdToken(bearer[1]);
    } catch {
      return res.status(401).json({error: "Sign in again."});
    }

    const id = getTrackId(req.query.url);
    if (!id) return res.status(400).json({error: "Invalid Spotify track URL."});
    if (!env.SPOTIFY_CLIENT_ID || !env.SPOTIFY_CLIENT_SECRET) {
      return res.status(503).json({error: "Spotify lookup is unavailable."});
    }

    try {
      const token = await getAccessToken();
      const trackResponse = await fetch(
          "https://api.spotify.com/v1/tracks/" + id,
          {headers: {Authorization: "Bearer " + token},
            signal: global.AbortSignal.timeout(5000)},
      );
      if (!trackResponse.ok) {
        if (trackResponse.status === 401) cachedToken = null;
        const status = trackResponse.status === 404 ? 404 : 502;
        return res.status(status).json({error: "Spotify track lookup failed."});
      }
      const track = await trackResponse.json();
      // Only return fields that can be stored and read by the capsule contract.
      const name = typeof track.name === "string" && track.name.trim();
      const artists = Array.isArray(track.artists) ? track.artists
          .map((artist) => artist && artist.name)
          .filter((artist) => typeof artist === "string" && artist.trim())
          .map((artist) => artist.trim()) : [];
      if (track.id !== id || !name || name.length > 500 || !artists.length ||
          artists.join(", ").length > 1000) {
        return res.status(502).json({error: "Invalid Spotify track response."});
      }
      return res.status(200).json({
        id, name, artistNames: artists, artworkUrl: getArtworkUrl(track),
      });
    } catch {
      return res.status(502).json({error: "Could not reach Spotify."});
    }
  };
}

module.exports = {createLookup};
