const {setGlobalOptions} = require("firebase-functions");
const {onRequest} = require("firebase-functions/v2/https");

setGlobalOptions({maxInstances: 10});

const CLIENT_ID = process.env.SPOTIFY_CLIENT_ID;
const CLIENT_SECRET = process.env.SPOTIFY_CLIENT_SECRET;

let cachedToken = null;
let tokenExpiresAt = 0;

/**
 * Extracts a Spotify track ID from a track URL.
 * @param {string} value The Spotify track URL.
 * @return {?string} The track ID, or null if the URL is invalid.
 */
function getTrackId(value) {
  try {
    const url = new URL(value);

    if (url.hostname !== "open.spotify.com") return null;

    const parts = url.pathname.split("/").filter(Boolean);
    if (parts.length < 2 || parts[0] !== "track") return null;

    const id = parts[1];
    return /^[A-Za-z0-9]{22}$/.test(id) ? id : null;
  } catch (error) {
    return null;
  }
}

/**
 * Returns the first album artwork URL, if available.
 * @param {Object} track The Spotify track response.
 * @return {?string} The artwork URL, or null if unavailable.
 */
async function getAccessToken() {
  if (cachedToken && Date.now() < tokenExpiresAt) {
    return cachedToken;
  }

  const credentials = Buffer
      .from(`${CLIENT_ID}:${CLIENT_SECRET}`)
      .toString("base64");

  const response = await fetch("https://accounts.spotify.com/api/token", {
    method: "POST",
    headers: {
      "authorization": `Basic ${credentials}`,
      "Content-Type": "application/x-www-form-urlencoded",
    },
    body: "grant_type=client_credentials",
  });

  if (!response.ok) {
    throw new Error(`Spotify token request failed (${response.status})`);
  }

  const data = await response.json();
  cachedToken = data.access_token;
  tokenExpiresAt = Date.now() + Math.max(0, data.expires_in - 60) * 1000;

  return cachedToken;
}

/**
 * Returns the first album artwork URL, if available.
 * @param {Object} track - Spotify track response.
 * @return {string|null} Artwork URL, or null if unavailable.
 */
function getArtworkUrl(track) {
  if (track.album && track.album.images && track.album.images.length > 0) {
    return track.album.images[0].url;
  }

  return null;
}

exports.lookupSpotifyTrack = onRequest(async (request, response) => {
  response.set("Content-Type", "application/json; charset=utf-8");

  if (request.method !== "GET") {
    response.status(405).json({error: "Method not allowed."});
    return;
  }

  const trackId = getTrackId(request.query.url || "");

  if (!trackId) {
    response.status(400).json({
      error: "Provide a valid Spotify track URL.",
    });
    return;
  }

  if (!CLIENT_ID || !CLIENT_SECRET) {
    response.status(500).json({
      error: "Spotify credentials are not configured.",
    });
    return;
  }

  try {
    const token = await getAccessToken();
    const spotifyResponse = await fetch(
        `https://api.spotify.com/v1/tracks/${trackId}`,
        {headers: {Authorization: `Bearer ${token}`}},
    );

    if (!spotifyResponse.ok) {
      response.status(spotifyResponse.status).json({
        error: `Spotify track lookup failed (${spotifyResponse.status}).`,
      });
      return;
    }

    const track = await spotifyResponse.json();

    response.status(200).json({
      id: track.id,
      name: track.name,
      artistNames: track.artists.map((artist) => artist.name),
      artworkUrl: getArtworkUrl(track),
    });
  } catch (error) {
    response.status(502).json({error: "Could not reach Spotify."});
  }
});
