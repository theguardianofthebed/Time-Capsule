const {initializeApp} = require("firebase-admin/app");
const {getAuth} = require("firebase-admin/auth");
const {onRequest} = require("firebase-functions/v2/https");
const {createLookup} = require("./spotify-lookup");

initializeApp();

exports.lookupSpotifyTrack = onRequest({maxInstances: 10}, createLookup({
  verifyIdToken: (token) => getAuth().verifyIdToken(token),
  fetch: (...args) => global.fetch(...args),
  env: process.env,
}));
