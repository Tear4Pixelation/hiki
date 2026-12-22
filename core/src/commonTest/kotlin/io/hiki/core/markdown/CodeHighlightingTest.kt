package io.hiki.core.markdown

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CodeHighlightingTest {
    /** The tokens as "kind:text" for readable assertions. */
    private fun tokens(language: String, code: String): List<String> =
        CodeHighlighting.tokens(language, code).map { "${it.kind}:${code.substring(it.start, it.end)}" }

    @Test
    fun kotlinKeywordsTypesStringsNumbersComments() {
        val code = "val name: String = \"hi\" // note\nfun f() = 42L /* block */"
        assertEquals(
            listOf("Keyword:val", "Type:String", "String:\"hi\"", "Comment:// note", "Keyword:fun", "Number:42L", "Comment:/* block */"),
            tokens("kotlin", code),
        )
    }

    @Test
    fun aliasesAndCaseOfTheInfoString() {
        assertEquals(tokens("kotlin", "val x"), tokens("KT", "val x"))
        assertEquals(listOf("Keyword:def", "Comment:# c"), tokens("py", "def f(): # c"))
    }

    @Test
    fun unknownLanguagesAndEmptyCodeStayPlain() {
        assertEquals(emptyList(), tokens("", "val x = 1"))
        assertEquals(emptyList(), tokens("brainfuck", "+++"))
        assertEquals(emptyList(), tokens("kotlin", ""))
    }

    @Test
    fun unclosedStringsEndAtTheLineAndCommentsAtTheEnd() {
        assertEquals(listOf("String:\"open", "Keyword:val"), tokens("kotlin", "\"open\nval"))
        assertEquals(listOf("Comment:/* never closed\nval"), tokens("kotlin", "/* never closed\nval"))
        assertEquals(listOf("String:`multi\nline`"), tokens("js", "`multi\nline`"))
    }

    @Test
    fun pythonTripleQuotesAndDecorators() {
        assertEquals(listOf("Type:@cache", "Keyword:def", "String:\"\"\"doc\nmore\"\"\""), tokens("python", "@cache\ndef f(): \"\"\"doc\nmore\"\"\""))
    }

    @Test
    fun jsonKeysDifferFromValues() {
        assertEquals(
            listOf("Property:\"a\"", "String:\"b\"", "Property:\"n\"", "Number:1.5", "Property:\"t\"", "Keyword:true"),
            tokens("json", """{"a": "b", "n": 1.5, "t": true}"""),
        )
    }

    @Test
    fun shellHashIsACommentOnlyAfterSpaceAndVariablesAreMarked() {
        assertEquals(listOf("Keyword:echo", "Type:\$#", "Comment:# count"), tokens("bash", "echo $# # count"))
        assertEquals(listOf("Keyword:echo", "Type:\${HOME}", "Type:\$PATH"), tokens("sh", "echo \${HOME} \$PATH"))
    }

    @Test
    fun sqlKeywordsInAnyCase() {
        assertEquals(listOf("Keyword:SELECT", "Keyword:from", "String:'x'", "Comment:-- c"), tokens("sql", "SELECT a from t where_ = 'x' -- c"))
    }

    @Test
    fun yamlKeysCommentsAndValues() {
        assertEquals(listOf("Property:name", "String:\"x\"", "Property:on", "Keyword:true", "Comment:# c"), tokens("yaml", "name: \"x\"\non: true # c"))
    }

    @Test
    fun cssPropertiesOnlyInsideRules() {
        assertEquals(
            listOf("Keyword:@media", "Property:color", "Number:#fff", "Property:margin", "Number:4px"),
            tokens("css", "@media a:hover { color: #fff; margin: 4px }"),
        )
    }

    @Test
    fun htmlTagsAttributesAndComments() {
        assertEquals(
            listOf("Comment:<!-- c -->", "Tag:a", "Property:href", "String:\"x\"", "Tag:a"),
            tokens("html", "<!-- c --><a href=\"x\">text</a>"),
        )
    }

    @Test
    fun rustLifetimesAreNotStrings() {
        assertEquals(listOf("Keyword:fn", "Type:str"), tokens("rust", "fn f<'a>(x: &'a str)"))
    }

    @Test
    fun cPreprocessorAndGoTypes() {
        assertEquals(listOf("Keyword:#include", "Type:int"), tokens("c", "#include <x>\nint"))
        assertEquals(listOf("Keyword:func", "Type:string", "Keyword:nil"), tokens("go", "func f() string { nil }"))
    }

    @Test
    fun markdownHeadingsMarkersAndCodeSpans() {
        assertEquals(listOf("Keyword:# Title", "Keyword:-", "String:`code`"), tokens("md", "# Title\n- item `code`"))
    }

    @Test
    fun tokensAreOrderedAndInsideTheCode() {
        val code = "fun main() { println(\"x\" + 1) } // end"
        val found = CodeHighlighting.tokens("kotlin", code)
        assertTrue(found.zipWithNext().all { (first, second) -> first.end <= second.start })
        assertTrue(found.all { it.start >= 0 && it.end <= code.length })
    }

    @Test
    fun veryLongCodeIsLeftPlain() {
        assertEquals(emptyList(), CodeHighlighting.tokens("kotlin", "val x\n".repeat(CodeHighlighting.MAX_LENGTH)))
    }
}
