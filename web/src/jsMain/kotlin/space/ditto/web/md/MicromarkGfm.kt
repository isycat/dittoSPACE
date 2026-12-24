@file:JsModule("micromark-extension-gfm")
@file:JsNonModule

package space.ditto.web.md

/** GitHub's additions: tables, task lists, strikethrough, bare links and footnotes. */
external fun gfm(): dynamic

external fun gfmHtml(): dynamic
