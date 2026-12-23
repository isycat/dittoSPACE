// Runtime config. In production the backend serves this file with the real Firebase web config
// (public values, not secrets) and no emulator block. Locally it targets the Firebase emulators with a
// demo- project id, which the emulators accept without any real Firebase project.
window.DITTOSPACE_CONFIG = {
  firebase: { apiKey: "demo-key", authDomain: "demo-dittospace.firebaseapp.com", projectId: "demo-dittospace" },
  emulators: { auth: "http://127.0.0.1:9099", firestoreHost: "127.0.0.1", firestorePort: 8080 },
  project: "examplecad",
  projectName: "Example CAD"
};
