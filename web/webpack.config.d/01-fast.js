// Speed up production webpack: reuse a rolling filesystem cache across builds and skip parsing pre-minified mermaid.min.js.
const path = require("path");
config.cache = {
    type: "filesystem",
    cacheDirectory: path.resolve(__dirname, "../../.webpack-cache"),
};
config.module = config.module || {};
config.module.noParse = /mermaid\.min\.js$/;
