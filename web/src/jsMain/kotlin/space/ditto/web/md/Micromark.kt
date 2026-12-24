@file:JsModule("micromark")
@file:JsNonModule

package space.ditto.web.md

/** micromark: CommonMark parser, extended to GitHub Flavored Markdown. https://github.com/micromark/micromark */
external fun parse(options: dynamic): dynamic

external fun preprocess(): dynamic

external fun postprocess(events: dynamic): Array<dynamic>

external fun compile(options: dynamic): dynamic
