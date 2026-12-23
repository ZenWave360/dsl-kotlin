package io.zenwave360.language.docs.pages

/**
 * A whole section of a page that can be placed on its own. [id] is stable: callers save it. [render] gives the section with its
 * `##` heading, or an empty string when the model has nothing for it. [C] is the content of one source, bound to a page.
 */
internal class Block<C>(val id: String, val title: String, val render: (C) -> String)
