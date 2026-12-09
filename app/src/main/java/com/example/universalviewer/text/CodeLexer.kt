package com.example.universalviewer.text

/** Token kinds produced by [CodeLexer]; the Android layer maps them to palette colours. */
object Tok {
    const val KEYWORD = 1
    const val TYPE = 2
    const val STRING = 3
    const val COMMENT = 4
    const val NUMBER = 5
    const val FUNCTION = 6
    const val ANNOTATION = 7
    const val TAG = 8
    const val PROPERTY = 9
    const val CONSTANT = 10
    const val OPERATOR = 11
    const val ERROR = 12
    const val WARN = 13
    const val INFO = 14
    const val HEADING = 15
    const val EMPHASIS = 16
    const val ADDED = 17
    const val REMOVED = 18
}

fun interface SpanSink { fun span(start: Int, end: Int, kind: Int) }

enum class Family { PLAIN, GENERIC, MARKUP, CSS, JSON, YAML, INI, LATEX, BIBTEX, MARKDOWN, LOG, SUBTITLE, DIFF }

class LanguageSpec(
    val name: String,
    val family: Family,
    val lineComments: List<String> = emptyList(),
    val blockStart: String? = null,
    val blockEnd: String? = null,
    val nestedBlock: Boolean = false,
    val quotes: String = "\"'",
    val triple: Boolean = false,
    val keywords: Set<String> = emptySet(),
    val types: Set<String> = emptySet(),
    val constants: Set<String> = emptySet(),
    val caseInsensitive: Boolean = false,
    val preprocessor: Boolean = false,
    val annotation: Boolean = false,
    val dollarVars: Boolean = false,
    val capitalizedTypes: Boolean = true,
    val lifetimes: Boolean = false,
    val luaLong: Boolean = false
)

object Languages {
    private fun w(s: String): Set<String> = s.split(' ', '\n').filter { it.isNotBlank() }.toSet()

    private val cTypes = w("int long short char float double void unsigned signed bool size_t uint8_t uint16_t uint32_t uint64_t int8_t int16_t int32_t int64_t wchar_t ssize_t ptrdiff_t")
    private val cKw = w("auto break case const continue default do else enum extern for goto if inline register restrict return sizeof static struct switch typedef union volatile while _Bool _Complex alignas alignof")
    private val cppKw = cKw + w("class namespace template typename public private protected virtual override final new delete this using try catch throw constexpr noexcept nullptr operator friend explicit mutable static_cast dynamic_cast reinterpret_cast const_cast decltype thread_local concept requires co_await co_return co_yield export import module")
    private val javaKw = w("abstract assert break case catch class const continue default do else enum extends final finally for goto if implements import instanceof interface native new package private protected public return static strictfp super switch synchronized this throw throws transient try volatile while record sealed permits var yield non-sealed")
    private val javaTypes = w("boolean byte char double float int long short void String Object Integer Long Double Boolean List Map Set")
    private val ktKw = w("as break class continue do else for fun if in interface is object package return super this throw try typealias val var when while by catch constructor delegate dynamic field file finally get import init param property receiver set setparam value where abstract actual annotation companion const crossinline data enum expect external final infix inline inner internal lateinit noinline open operator out override private protected public reified sealed suspend tailrec vararg")
    private val ktTypes = w("Int Long Short Byte Float Double Boolean Char String Unit Any Nothing List Map Set Array")
    private val jsKw = w("as async await break case catch class const continue debugger default delete do else export extends finally for from function get if import in instanceof let new of return set static super switch this throw try typeof var void while with yield enum implements interface package private protected public abstract declare readonly namespace type keyof infer satisfies is asserts override")
    private val goKw = w("break default func interface select case defer go map struct chan else goto package switch const fallthrough if range type continue for import return var")
    private val rustKw = w("as async await break const continue crate dyn else enum extern fn for if impl in let loop match mod move mut pub ref return self Self static struct super trait type unsafe use where while macro_rules union")
    private val rustTypes = w("i8 i16 i32 i64 i128 isize u8 u16 u32 u64 u128 usize f32 f64 bool char str String Vec Option Result Box")
    private val swiftKw = w("associatedtype class deinit enum extension fileprivate func import init inout internal let open operator private protocol public rethrows static struct subscript typealias var break case continue default defer do else fallthrough for guard if in repeat return switch where while as catch is super self Self throw throws try async await actor some any")
    private val dartKw = w("abstract as assert async await break case catch class const continue covariant default deferred do dynamic else enum export extends extension external factory final finally for Function get hide if implements import in interface is late library mixin new on operator part required rethrow return set show static super switch sync this throw try typedef var void while with yield")
    private val csKw = w("abstract as base break case catch checked class const continue default delegate do else enum event explicit extern finally fixed for foreach goto if implicit in interface internal is lock namespace new operator out override params private protected public readonly ref return sealed sizeof stackalloc static struct switch this throw try typeof unchecked unsafe using virtual volatile while async await var record init required with yield partial get set where")
    private val csTypes = w("bool byte char decimal double float int long object sbyte short string uint ulong ushort void dynamic String Int32 Int64 List Dictionary")
    private val phpKw = w("abstract and array as break callable case catch class clone const continue declare default die do echo else elseif empty enddeclare endfor endforeach endif endswitch endwhile eval exit extends final finally fn for foreach function global goto if implements include include_once instanceof insteadof interface isset list match namespace new or print private protected public readonly require require_once return static switch throw trait try unset use var while xor yield")
    private val rubyKw = w("alias and begin break case class def defined? do else elsif end ensure for if in module next not or redo rescue retry return self super then undef unless until when while yield __method__ attr_accessor attr_reader attr_writer require require_relative include extend puts")
    private val pyKw = w("and as assert async await break class continue def del elif else except finally for from global if import in is lambda match case nonlocal not or pass raise return try while with yield")
    private val pyTypes = w("int str float bool list dict set tuple bytes object type self cls print len range")
    private val shKw = w("if then else elif fi for in do done case esac while until function select time coproc return exit break continue export local readonly declare unset shift trap source alias echo cd set eval exec test")
    private val sqlKw = w("select from where insert into values update delete create alter drop table database index view join left right inner outer full cross on group by order having limit offset union all distinct as and or not null is like in between case when then else end primary key foreign references default unique check constraint set exists asc desc with recursive returning begin commit rollback transaction grant revoke truncate pragma explain using natural over partition window")
    private val sqlTypes = w("int integer bigint smallint tinyint decimal numeric float real double boolean bool char varchar text blob date time datetime timestamp serial uuid json jsonb")
    private val luaKw = w("and break do else elseif end false for function goto if in local nil not or repeat return then true until while")
    private val rKw = w("if else repeat while function for next break in TRUE FALSE NULL NA Inf NaN library require return")
    private val perlKw = w("my our local sub package use no if elsif else unless while until for foreach do last next redo return and or not xor eq ne lt gt le ge cmp print say die warn require")
    private val scalaKw = w("abstract case catch class def do else extends false final finally for forSome if implicit import lazy match new null object override package private protected return sealed super this throw trait true try type val var while with yield given using enum export then")
    private val hsKw = w("case class data default deriving do else foreign if import in infix infixl infixr instance let module newtype of then type where forall qualified as hiding")
    private val pwshKw = w("begin break catch class continue data do dynamicparam else elseif end enum exit filter finally for foreach from function if in param process return switch throw trap try until using var while workflow")
    private val vbKw = w("AddHandler As Boolean ByRef ByVal Byte Case Catch Class Const Continue Dim Do Double Each Else ElseIf End Enum Exit False Finally For Friend Function Get If Implements Imports In Inherits Integer Interface Is Let Long Loop Me Module MustInherit MustOverride Namespace New Next Nothing Not Of On Option Optional Or Overloads Overrides Private Property Protected Public ReadOnly ReDim Return Select Set Shared Short Single Static String Structure Sub Then Throw To True Try Using Wend When While With WriteOnly")
    private val elixirKw = w("def defp defmodule defmacro defstruct do end if else cond case when fn for with unless import alias use require quote unquote raise rescue try catch after receive send spawn true false nil and or not in")
    private val solKw = w("pragma contract library interface function modifier event struct enum mapping address uint int bool string bytes public private internal external view pure payable constant returns return if else for while do break continue emit require assert revert import is memory storage calldata new delete using constructor fallback receive")
    private val protoKw = w("syntax package import option message enum service rpc returns stream oneof map repeated optional required reserved extensions extend true false")
    private val cmakeKw = w("if else elseif endif foreach endforeach while endwhile function endfunction macro endmacro set unset add_executable add_library target_link_libraries include find_package project cmake_minimum_required option message install")
    private val dockerKw = w("FROM RUN CMD LABEL EXPOSE ENV ADD COPY ENTRYPOINT VOLUME USER WORKDIR ARG ONBUILD STOPSIGNAL HEALTHCHECK SHELL AS")
    private val makeKw = w("ifeq ifneq ifdef ifndef else endif include define endef export override vpath")
    private val batKw = w("echo set if else for in do goto call exit rem pause cd dir copy move del type start setlocal endlocal not exist errorlevel")
    private val consts = w("true false null nil None True False undefined NaN Infinity nullptr NULL")

    private fun cLike(name: String, kw: Set<String>, types: Set<String> = emptySet(), extra: LanguageSpec.() -> Unit = {}): LanguageSpec =
        LanguageSpec(name, Family.GENERIC, listOf("//"), "/*", "*/", false, "\"'", false, kw, types, consts, false, false, false, false, true).also { it.extra() }

    private val specs: Map<String, LanguageSpec> by lazy {
        val m = HashMap<String, LanguageSpec>()
        fun put(spec: LanguageSpec, vararg exts: String) { for (e in exts) m[e] = spec }
        put(LanguageSpec("python", Family.GENERIC, listOf("#"), null, null, false, "\"'", true, pyKw, pyTypes, consts, false, false, true, false, true), "py", "pyw", "pyi", "pyx", "gyp", "bzl", "star")
        put(LanguageSpec("kotlin", Family.GENERIC, listOf("//"), "/*", "*/", true, "\"'`", true, ktKw, ktTypes, consts, false, false, true), "kt", "kts")
        put(LanguageSpec("java", Family.GENERIC, listOf("//"), "/*", "*/", false, "\"'", true, javaKw, javaTypes, consts, false, false, true), "java", "jsp")
        put(LanguageSpec("groovy", Family.GENERIC, listOf("//"), "/*", "*/", false, "\"'", true, javaKw + w("def in as trait"), javaTypes, consts, false, false, true), "groovy", "gradle", "gvy")
        put(LanguageSpec("c", Family.GENERIC, listOf("//"), "/*", "*/", false, "\"'", false, cKw, cTypes, consts, false, true), "c", "h")
        put(LanguageSpec("cpp", Family.GENERIC, listOf("//"), "/*", "*/", false, "\"'", false, cppKw, cTypes, consts, false, true), "cc", "cpp", "cxx", "hpp", "hh", "hxx", "ino", "cu", "cuh", "mm", "m", "inl")
        put(LanguageSpec("csharp", Family.GENERIC, listOf("//"), "/*", "*/", false, "\"'", true, csKw, csTypes, consts, false, true), "cs", "csx")
        put(LanguageSpec("javascript", Family.GENERIC, listOf("//"), "/*", "*/", false, "\"'`", false, jsKw, w("string number boolean any void never unknown object symbol bigint Array Promise Map Set Date Error"), consts, false, false, true), "js", "mjs", "cjs", "jsx", "ts", "tsx", "mts", "cts")
        put(LanguageSpec("go", Family.GENERIC, listOf("//"), "/*", "*/", false, "\"'`", false, goKw, w("int int8 int16 int32 int64 uint uint8 uint16 uint32 uint64 uintptr float32 float64 complex64 complex128 string bool byte rune error any"), consts, false), "go")
        put(LanguageSpec("rust", Family.GENERIC, listOf("//"), "/*", "*/", true, "\"'", false, rustKw, rustTypes, consts, lifetimes = true), "rs")
        put(LanguageSpec("swift", Family.GENERIC, listOf("//"), "/*", "*/", true, "\"'", true, swiftKw, w("Int Double Float Bool String Character Array Dictionary Set Optional Any AnyObject Void"), consts, false, false, true), "swift")
        put(LanguageSpec("dart", Family.GENERIC, listOf("//"), "/*", "*/", false, "\"'", true, dartKw, w("int double num bool String List Map Set Object dynamic void Future Stream"), consts, false, false, true), "dart")
        put(LanguageSpec("scala", Family.GENERIC, listOf("//"), "/*", "*/", true, "\"'", true, scalaKw, ktTypes, consts, false, false, true), "scala", "sc", "sbt")
        put(LanguageSpec("php", Family.GENERIC, listOf("//", "#"), "/*", "*/", false, "\"'`", false, phpKw, w("int float string bool array object mixed void null"), consts, true, false, false, true), "php", "phtml", "php3", "php4", "php5")
        put(LanguageSpec("ruby", Family.GENERIC, listOf("#"), "=begin", "=end", false, "\"'`", false, rubyKw, emptySet(), consts, false, false, false, true), "rb", "rake", "gemspec", "ru", "podspec")
        put(LanguageSpec("perl", Family.GENERIC, listOf("#"), null, null, false, "\"'`", false, perlKw, emptySet(), consts, false, false, false, true), "pl", "pm", "t")
        put(LanguageSpec("lua", Family.GENERIC, listOf("--"), "--[[", "]]", false, "\"'", false, luaKw, emptySet(), consts, false, false, false, false, true, luaLong = true), "lua")
        put(LanguageSpec("r", Family.GENERIC, listOf("#"), null, null, false, "\"'`", false, rKw, emptySet(), consts), "r")
        put(LanguageSpec("sql", Family.GENERIC, listOf("--", "#"), "/*", "*/", false, "\"'`", false, sqlKw, sqlTypes, consts, true, false, false, false, false), "sql", "ddl", "dml", "psql", "mysql", "pgsql", "hql")
        val shell = LanguageSpec("shell", Family.GENERIC, listOf("#"), null, null, false, "\"'`", false, shKw, emptySet(), consts, false, false, false, true, false)
        put(shell, "sh", "bash", "zsh", "ksh", "fish", "bashrc", "zshrc", "profile", "bash_profile", "envrc")
        put(LanguageSpec("powershell", Family.GENERIC, listOf("#"), "<#", "#>", false, "\"'", false, pwshKw, emptySet(), consts, true, false, false, true, false), "ps1", "psm1", "psd1")
        put(LanguageSpec("batch", Family.GENERIC, listOf("::", "rem ", "REM "), null, null, false, "\"", false, batKw, emptySet(), emptySet(), true, false, false, true, false), "bat", "cmd")
        put(LanguageSpec("haskell", Family.GENERIC, listOf("--"), "{-", "-}", true, "\"'", false, hsKw, emptySet(), consts), "hs", "lhs")
        put(LanguageSpec("elixir", Family.GENERIC, listOf("#"), null, null, false, "\"'", true, elixirKw, emptySet(), consts), "ex", "exs", "erl", "hrl")
        put(LanguageSpec("solidity", Family.GENERIC, listOf("//"), "/*", "*/", false, "\"'", false, solKw, emptySet(), consts), "sol")
        put(LanguageSpec("proto", Family.GENERIC, listOf("//"), "/*", "*/", false, "\"'", false, protoKw, w("int32 int64 uint32 uint64 sint32 sint64 fixed32 fixed64 float double bool string bytes"), consts), "proto")
        put(LanguageSpec("vb", Family.GENERIC, listOf("'"), null, null, false, "\"", false, vbKw, emptySet(), emptySet(), true), "vb", "vbs", "bas")
        put(LanguageSpec("fsharp", Family.GENERIC, listOf("//"), "(*", "*)", true, "\"'", true, w("abstract and as assert base begin class default delegate do done downcast downto elif else end exception extern false finally fixed for fun function global if in inherit inline interface internal lazy let match member module mutable namespace new null of open or override private public rec return sig static struct then to true try type upcast use val void when while with yield"), emptySet(), consts), "fs", "fsx", "fsi")
        put(LanguageSpec("zig", Family.GENERIC, listOf("//"), null, null, false, "\"'", false, w("const var fn pub return if else while for switch break continue defer errdefer try catch struct enum union error comptime inline extern export test orelse and or"), emptySet(), consts), "zig")
        put(LanguageSpec("nim", Family.GENERIC, listOf("#"), "#[", "]#", true, "\"'", true, w("proc func method iterator template macro let var const type object enum if elif else when case of for while break continue return yield import from include export block try except finally raise discard and or not in is as"), emptySet(), consts), "nim")
        put(LanguageSpec("graphql", Family.GENERIC, listOf("#"), null, null, false, "\"", true, w("query mutation subscription fragment on type interface union enum scalar input extend schema directive implements"), w("Int Float String Boolean ID"), consts), "graphql", "gql")
        put(LanguageSpec("makefile", Family.GENERIC, listOf("#"), null, null, false, "\"'", false, makeKw, emptySet(), emptySet(), false, false, false, true, false), "mk", "make", "makefile")
        put(LanguageSpec("cmake", Family.GENERIC, listOf("#"), null, null, false, "\"", false, cmakeKw, emptySet(), emptySet(), true, false, false, true, false), "cmake")
        put(LanguageSpec("dockerfile", Family.GENERIC, listOf("#"), null, null, false, "\"'", false, dockerKw, emptySet(), emptySet(), false, false, false, true, false), "dockerfile")
        put(LanguageSpec("assembly", Family.GENERIC, listOf(";", "#", "//"), "/*", "*/", false, "\"'", false, w("mov add sub mul div push pop call ret jmp je jne jg jl cmp lea int nop and or xor not shl shr inc dec test section global extern db dw dd dq"), emptySet(), emptySet(), true), "asm", "s")
        // markup & data families
        val markup = LanguageSpec("markup", Family.MARKUP)
        put(markup, "html", "htm", "xhtml", "xml", "xsd", "xsl", "xslt", "svg", "plist", "rss", "atom", "kml", "gpx", "xaml", "csproj", "vbproj", "props", "targets", "resx", "wsdl", "vue", "svelte", "astro", "jsp", "ttml", "smil", "opf", "ncx", "mxml", "fxml", "storyboard", "xib", "iml")
        put(LanguageSpec("css", Family.CSS, listOf("//"), "/*", "*/"), "css", "scss", "sass", "less", "styl")
        put(LanguageSpec("json", Family.JSON, listOf("//"), "/*", "*/"), "json", "json5", "jsonc", "geojson", "map", "webmanifest", "jsonl", "ndjson", "ipynb", "har", "lock")
        put(LanguageSpec("yaml", Family.YAML), "yaml", "yml")
        put(LanguageSpec("toml", Family.INI, listOf("#")), "toml")
        put(LanguageSpec("ini", Family.INI, listOf(";", "#")), "ini", "cfg", "conf", "cnf", "desktop", "editorconfig", "gitconfig", "service", "repo")
        put(LanguageSpec("properties", Family.INI, listOf("#", "!")), "properties", "env", "prop")
        put(LanguageSpec("latex", Family.LATEX), "tex", "ltx", "sty", "cls", "dtx", "ins", "aux", "toc", "lof", "lot", "bbl", "latex")
        put(LanguageSpec("bibtex", Family.BIBTEX), "bib")
        put(LanguageSpec("markdown", Family.MARKDOWN), "md", "markdown", "mdown", "mkdn", "mdx", "rst", "adoc", "asciidoc", "org", "textile")
        put(LanguageSpec("log", Family.LOG), "log", "out", "err", "trace")
        put(LanguageSpec("subtitle", Family.SUBTITLE), "srt", "vtt", "ass", "ssa", "sub", "smi", "lrc")
        put(LanguageSpec("diff", Family.DIFF), "diff", "patch")
        m
    }

    /** Chooses a language from the file name (special names first) or its extension; null means plain text. */
    fun forFile(fileName: String, extension: String): LanguageSpec? {
        val lower = fileName.substringAfterLast('/').lowercase()
        when (lower) {
            "dockerfile", "containerfile" -> return specs["dockerfile"]
            "makefile", "gnumakefile" -> return specs["makefile"]
            "cmakelists.txt" -> return specs["cmake"]
            "gemfile", "rakefile", "vagrantfile", "podfile", "fastfile", "brewfile" -> return specs["rb"]
            "build.gradle", "settings.gradle" -> return specs["gradle"]
            ".bashrc", ".zshrc", ".profile", ".bash_profile" -> return specs["sh"]
            ".gitignore", ".dockerignore", ".gitattributes", ".npmignore" -> return LanguageSpec("ignore", Family.INI, listOf("#"))
            "requirements.txt", "constraints.txt" -> return LanguageSpec("requirements", Family.INI, listOf("#"))
        }
        return specs[extension.lowercase()]
    }
}

/**
 * Line-oriented lexer: [lexLine] colours one line given the state carried over from the previous line and returns
 * the state to carry on. States encode multi-line constructs (block comments, triple-quoted strings, HTML comments,
 * YAML block scalars...), so any block of lines can be highlighted from a known checkpoint state.
 */
class CodeLexer(val spec: LanguageSpec) {

    fun lexLine(line: String, startState: Int, sink: SpanSink): Int = when (spec.family) {
        Family.GENERIC -> lexGeneric(line, startState, sink)
        Family.MARKUP -> lexMarkup(line, startState, sink)
        Family.CSS -> lexCss(line, startState, sink)
        Family.JSON -> lexJson(line, startState, sink)
        Family.YAML -> lexYaml(line, startState, sink)
        Family.INI -> lexIni(line, startState, sink)
        Family.LATEX -> lexLatex(line, startState, sink)
        Family.BIBTEX -> lexBibtex(line, sink).let { 0 }
        Family.MARKDOWN -> lexMarkdown(line, startState, sink)
        Family.LOG -> lexLog(line, sink).let { 0 }
        Family.SUBTITLE -> lexSubtitle(line, sink).let { 0 }
        Family.DIFF -> lexDiff(line, sink).let { 0 }
        Family.PLAIN -> 0
    }

    // ---- shared helpers ----------------------------------------------------------------

    private fun isIdentStart(c: Char) = c == '_' || c.isLetter()
    private fun isIdentPart(c: Char) = c == '_' || c.isLetterOrDigit()

    private fun startsWithAt(line: String, i: Int, s: String): Boolean = line.startsWith(s, i)

    /** Finds the end (exclusive) of a quoted string starting at [i] (the quote), honouring backslash escapes. */
    private fun scanString(line: String, i: Int, quote: Char): Int {
        var j = i + 1
        while (j < line.length) {
            val c = line[j]
            if (c == '\\' && quote != '`' || (c == '\\' && quote == '`' && false)) { j += 2; continue }
            if (c == quote) return j + 1
            j++
        }
        return line.length
    }

    private fun scanNumber(line: String, start: Int): Int {
        var j = start
        val n = line.length
        if (line[j] == '0' && j + 1 < n && (line[j + 1] == 'x' || line[j + 1] == 'X' || line[j + 1] == 'b' || line[j + 1] == 'B' || line[j + 1] == 'o')) {
            j += 2
            while (j < n && (line[j].isLetterOrDigit() || line[j] == '_')) j++
            return j
        }
        while (j < n) {
            val c = line[j]
            if (c.isDigit() || c == '_') j++
            else if (c == '.' && j + 1 < n && line[j + 1].isDigit()) j++
            else if ((c == 'e' || c == 'E') && j + 1 < n && (line[j + 1].isDigit() || ((line[j + 1] == '+' || line[j + 1] == '-') && j + 2 < n && line[j + 2].isDigit()))) j += 2
            else if (c.isLetter() && j > start && j - start <= 12) j++ // suffixes: 10L, 1.5f, 3u8
            else break
        }
        return j
    }

    // ---- generic C-like / scripting languages -----------------------------------------------

    private val keywordSet: Set<String> = if (spec.caseInsensitive) spec.keywords.map { it.lowercase() }.toSet() else spec.keywords
    private val typeSet: Set<String> = if (spec.caseInsensitive) spec.types.map { it.lowercase() }.toSet() else spec.types

    private fun lexGeneric(line: String, startState: Int, sink: SpanSink): Int {
        var state = startState
        var i = 0
        val n = line.length
        val blockStart = spec.blockStart
        val blockEnd = spec.blockEnd
        while (i < n) {
            // Continuations of multi-line constructs.
            if (state in 1..16 && blockEnd != null && blockStart != null) {
                var j = i
                var depth = state
                var closed = false
                while (j < n) {
                    if (line.startsWith(blockEnd, j)) {
                        j += blockEnd.length
                        depth--
                        if (depth == 0) { closed = true; break }
                    } else if (spec.nestedBlock && line.startsWith(blockStart, j)) {
                        j += blockStart.length
                        depth = minOf(depth + 1, 16)
                    } else j++
                }
                sink.span(i, if (closed) j else n, Tok.COMMENT)
                state = if (closed) 0 else depth
                i = if (closed) j else n
                continue
            }
            if (state == 20 || state == 21) {
                val q = if (state == 20) "\"\"\"" else "'''"
                var j = i
                var end = -1
                while (j < n) {
                    if (line[j] == '\\') { j += 2; continue }
                    if (line.startsWith(q, j)) { end = j + 3; break }
                    j++
                }
                sink.span(i, if (end >= 0) end else n, Tok.STRING)
                if (end >= 0) { state = 0; i = end } else i = n
                continue
            }
            if (state == 22) { // backtick template / raw string
                var j = i
                var end = -1
                while (j < n) {
                    if (line[j] == '\\' && !(spec.name == "go")) { j += 2; continue }
                    if (line[j] == '`') { end = j + 1; break }
                    j++
                }
                sink.span(i, if (end >= 0) end else n, Tok.STRING)
                if (end >= 0) { state = 0; i = end } else i = n
                continue
            }
            if (state == 23) { // lua long string [[ ]]
                val end = line.indexOf("]]", i)
                sink.span(i, if (end >= 0) end + 2 else n, Tok.STRING)
                if (end >= 0) { state = 0; i = end + 2 } else i = n
                continue
            }

            val c = line[i]
            if (c == ' ' || c == '\t') { i++; continue }

            // Comments.
            var lineComment = false
            for (lc in spec.lineComments) {
                if (line.startsWith(lc, i) && !(lc == "rem " && i > 0) && !(lc == "REM " && i > 0)) {
                    if (lc == "#" && spec.name == "c") break
                    // Lua "--[[" is a block comment, handled below.
                    if (spec.luaLong && line.startsWith("--[[", i)) break
                    lineComment = true
                    break
                }
            }
            if (lineComment) { sink.span(i, n, Tok.COMMENT); return state }
            if (blockStart != null && line.startsWith(blockStart, i)) {
                // Ruby =begin/=end only at line start.
                if (blockStart == "=begin" && i != 0) { i++; continue }
                var j = i + blockStart.length
                var depth = 1
                var closed = false
                if (blockStart == "=begin") { j = n } else {
                    while (j < n) {
                        if (blockEnd != null && line.startsWith(blockEnd, j)) {
                            j += blockEnd.length
                            depth--
                            if (depth == 0) { closed = true; break }
                        } else if (spec.nestedBlock && line.startsWith(blockStart, j)) {
                            j += blockStart.length
                            depth = minOf(depth + 1, 16)
                        } else j++
                    }
                }
                sink.span(i, if (closed) j else n, Tok.COMMENT)
                if (!closed) return depth.coerceAtLeast(1)
                i = j
                continue
            }
            if (blockStart == "=begin" && blockEnd == "=end" && line.startsWith("=end")) { sink.span(i, n, Tok.COMMENT); return 0 }

            // Strings.
            if (c == '"' || c == '\'' || c == '`') {
                if (spec.quotes.indexOf(c) >= 0) {
                    if (spec.triple && c != '`' && line.startsWith("$c$c$c", i)) {
                        val q = if (c == '"') "\"\"\"" else "'''"
                        var j = i + 3
                        var end = -1
                        while (j < n) {
                            if (line[j] == '\\') { j += 2; continue }
                            if (line.startsWith(q, j)) { end = j + 3; break }
                            j++
                        }
                        sink.span(i, if (end >= 0) end else n, Tok.STRING)
                        if (end < 0) return if (c == '"') 20 else 21
                        i = end
                        continue
                    }
                    if (c == '`') {
                        if (spec.name == "javascript" || spec.name == "kotlin" || spec.name == "go") {
                            if (spec.name != "kotlin") {
                                var j = i + 1
                                var end = -1
                                while (j < n) {
                                    if (line[j] == '\\' && spec.name != "go") { j += 2; continue }
                                    if (line[j] == '`') { end = j + 1; break }
                                    j++
                                }
                                sink.span(i, if (end >= 0) end else n, Tok.STRING)
                                if (end < 0) return 22
                                i = end
                                continue
                            }
                        }
                        val end = scanString(line, i, '`')
                        sink.span(i, end, Tok.STRING)
                        i = end
                        continue
                    }
                    if (c == '\'' && spec.lifetimes && i + 1 < n && isIdentStart(line[i + 1])) {
                        var j = i + 2
                        while (j < n && isIdentPart(line[j])) j++
                        if (j >= n || line[j] != '\'') { i = j; continue } // lifetime such as 'a
                    }
                    if (c == '\'' && spec.name == "vb") { i++; continue }
                    val end = scanString(line, i, c)
                    sink.span(i, end, Tok.STRING)
                    i = end
                    continue
                }
            }
            if (spec.luaLong && c == '[' && line.startsWith("[[", i)) {
                val end = line.indexOf("]]", i + 2)
                sink.span(i, if (end >= 0) end + 2 else n, Tok.STRING)
                if (end < 0) return 23
                i = end + 2
                continue
            }

            // Numbers.
            if (c.isDigit() || (c == '.' && i + 1 < n && line[i + 1].isDigit() && !(i > 0 && isIdentPart(line[i - 1])))) {
                if (i > 0 && isIdentPart(line[i - 1])) { i++; continue }
                val end = scanNumber(line, i)
                sink.span(i, end, Tok.NUMBER)
                i = end
                continue
            }

            // Preprocessor / directives.
            if (c == '#' && spec.preprocessor && line.substring(0, i).isBlank()) {
                var j = i + 1
                while (j < n && line[j].isWhitespace()) j++
                while (j < n && isIdentPart(line[j])) j++
                sink.span(i, j, Tok.ANNOTATION)
                i = j
                continue
            }
            if (c == '@' && spec.annotation && i + 1 < n && isIdentStart(line[i + 1])) {
                var j = i + 1
                while (j < n && (isIdentPart(line[j]) || line[j] == '.')) j++
                sink.span(i, j, Tok.ANNOTATION)
                i = j
                continue
            }
            if (c == '$' && spec.dollarVars && i + 1 < n && (isIdentStart(line[i + 1]) || line[i + 1] == '{' || line[i + 1].isDigit() || line[i + 1] in "@*#?!$-")) {
                var j = i + 1
                if (line[j] == '{') {
                    val close = line.indexOf('}', j)
                    j = if (close >= 0) close + 1 else n
                } else if (isIdentStart(line[j])) {
                    while (j < n && isIdentPart(line[j])) j++
                } else j++
                sink.span(i, j, Tok.PROPERTY)
                i = j
                continue
            }
            if (c == '@' && (spec.name == "ruby") && i + 1 < n && (isIdentStart(line[i + 1]) || line[i + 1] == '@')) {
                var j = i + 1
                while (j < n && (isIdentPart(line[j]) || line[j] == '@')) j++
                sink.span(i, j, Tok.PROPERTY)
                i = j
                continue
            }

            // Identifiers.
            if (isIdentStart(c) || (c == '$' && (spec.name == "javascript"))) {
                var j = i + 1
                while (j < n && (isIdentPart(line[j]) || (j > i && line[j] == '$' && spec.name == "javascript") || (spec.name == "ruby" && (line[j] == '?' || line[j] == '!') && j + 1 < n && !isIdentPart(line[j + 1])))) j++
                if (spec.name == "haskell" || spec.name == "lua" || spec.name == "elixir") { /* keep simple */ }
                val word = line.substring(i, j)
                val key = if (spec.caseInsensitive) word.lowercase() else word
                var k = j
                while (k < n && line[k] == ' ') k++
                val isCall = k < n && line[k] == '(' && !(spec.name == "sql" && keywordSet.contains(key))
                val kind = when {
                    key in keywordSet -> Tok.KEYWORD
                    word in spec.constants || key in spec.constants -> Tok.CONSTANT
                    key in typeSet -> Tok.TYPE
                    isCall -> Tok.FUNCTION
                    spec.capitalizedTypes && word[0].isUpperCase() && word.length > 1 && word.any { it.isLowerCase() } -> Tok.TYPE
                    else -> 0
                }
                if (kind != 0) sink.span(i, j, kind)
                i = j
                continue
            }
            i++
        }
        return state
    }

    // ---- HTML / XML --------------------------------------------------------------------

    // states: 0 text, 4 comment, 5 inside tag, 6 dq attribute string, 7 sq attribute string, 8 CDATA
    private fun lexMarkup(line: String, startState: Int, sink: SpanSink): Int {
        var state = startState
        var i = 0
        val n = line.length
        while (i < n) {
            when (state) {
                4 -> {
                    val end = line.indexOf("-->", i)
                    sink.span(i, if (end >= 0) end + 3 else n, Tok.COMMENT)
                    if (end >= 0) { state = 0; i = end + 3 } else i = n
                }
                8 -> {
                    val end = line.indexOf("]]>", i)
                    sink.span(i, if (end >= 0) end + 3 else n, Tok.STRING)
                    if (end >= 0) { state = 0; i = end + 3 } else i = n
                }
                6, 7 -> {
                    val q = if (state == 6) '"' else '\''
                    val end = line.indexOf(q, i)
                    sink.span(i, if (end >= 0) end + 1 else n, Tok.STRING)
                    if (end >= 0) { state = 5; i = end + 1 } else i = n
                }
                5 -> {
                    val c = line[i]
                    when {
                        c.isWhitespace() -> i++
                        c == '>' -> { sink.span(i, i + 1, Tok.TAG); state = 0; i++ }
                        c == '/' && i + 1 < n && line[i + 1] == '>' -> { sink.span(i, i + 2, Tok.TAG); state = 0; i += 2 }
                        c == '"' || c == '\'' -> {
                            val end = line.indexOf(c, i + 1)
                            if (end >= 0) { sink.span(i, end + 1, Tok.STRING); i = end + 1 }
                            else { sink.span(i, n, Tok.STRING); state = if (c == '"') 6 else 7; i = n }
                        }
                        c == '=' -> i++
                        else -> {
                            var j = i
                            while (j < n && !line[j].isWhitespace() && line[j] != '=' && line[j] != '>' && line[j] != '/' && line[j] != '"' && line[j] != '\'') j++
                            if (j == i) j++
                            sink.span(i, j, Tok.PROPERTY)
                            i = j
                        }
                    }
                }
                else -> {
                    val lt = line.indexOf('<', i)
                    // entities in text
                    val textEnd = if (lt >= 0) lt else n
                    var e = line.indexOf('&', i)
                    while (e in 0 until textEnd) {
                        val semi = line.indexOf(';', e)
                        if (semi in (e + 1)..minOf(textEnd - 1, e + 10)) { sink.span(e, semi + 1, Tok.CONSTANT); e = line.indexOf('&', semi + 1) } else e = line.indexOf('&', e + 1)
                    }
                    if (lt < 0) { i = n } else {
                        i = lt
                        when {
                            line.startsWith("<!--", i) -> { state = 4 }
                            line.startsWith("<![CDATA[", i) -> { state = 8 }
                            line.startsWith("<!", i) || line.startsWith("<?", i) -> {
                                val end = line.indexOf('>', i)
                                sink.span(i, if (end >= 0) end + 1 else n, Tok.ANNOTATION)
                                i = if (end >= 0) end + 1 else n
                            }
                            else -> {
                                var j = i + 1
                                if (j < n && line[j] == '/') j++
                                while (j < n && !line[j].isWhitespace() && line[j] != '>' && line[j] != '/') j++
                                if (j == i + 1) { i++ } else { sink.span(i, j, Tok.TAG); i = j; state = 5 }
                            }
                        }
                    }
                }
            }
        }
        return state
    }

    // ---- CSS / SCSS / Less -------------------------------------------------------------

    // state = depth * 2 + (1 if inside block comment)
    private fun lexCss(line: String, startState: Int, sink: SpanSink): Int {
        var inComment = (startState and 1) == 1
        var depth = startState shr 1
        var i = 0
        val n = line.length
        val selectorLine = line.contains('{')
        while (i < n) {
            if (inComment) {
                val end = line.indexOf("*/", i)
                sink.span(i, if (end >= 0) end + 2 else n, Tok.COMMENT)
                if (end >= 0) { inComment = false; i = end + 2 } else i = n
                continue
            }
            val c = line[i]
            when {
                c.isWhitespace() -> i++
                line.startsWith("/*", i) -> inComment = true.also { val end = line.indexOf("*/", i + 2); sink.span(i, if (end >= 0) end + 2 else n, Tok.COMMENT); if (end >= 0) { inComment = false; i = end + 2 } else i = n }
                line.startsWith("//", i) && spec.lineComments.isNotEmpty() -> { sink.span(i, n, Tok.COMMENT); i = n }
                c == '"' || c == '\'' -> { val end = scanString(line, i, c); sink.span(i, end, Tok.STRING); i = end }
                c == '{' -> { depth++; i++ }
                c == '}' -> { depth = maxOf(0, depth - 1); i++ }
                c == '@' -> {
                    var j = i + 1
                    while (j < n && (isIdentPart(line[j]) || line[j] == '-')) j++
                    sink.span(i, j, Tok.ANNOTATION); i = j
                }
                c == '#' && depth > 0 && !selectorLine -> {
                    var j = i + 1
                    while (j < n && line[j].isLetterOrDigit()) j++
                    sink.span(i, j, Tok.NUMBER); i = j
                }
                c.isDigit() || (c == '.' && i + 1 < n && line[i + 1].isDigit() && (depth > 0 && !selectorLine)) || (c == '-' && i + 1 < n && line[i + 1].isDigit() && depth > 0) -> {
                    var j = i + 1
                    while (j < n && (line[j].isLetterOrDigit() || line[j] == '.' || line[j] == '%')) j++
                    sink.span(i, j, Tok.NUMBER); i = j
                }
                c == '!' && line.startsWith("!important", i) -> { sink.span(i, i + 10, Tok.KEYWORD); i += 10 }
                isIdentStart(c) || c == '-' || c == '.' || c == '#' || c == ':' || c == '$' -> {
                    var j = i
                    if (c == '.' || c == '#' || c == ':' || c == '$') { j++; if (j < n && line[j] == ':') j++ }
                    while (j < n && (isIdentPart(line[j]) || line[j] == '-')) j++
                    if (j == i) j++
                    val word = line.substring(i, j)
                    var k = j
                    while (k < n && line[k] == ' ') k++
                    val isDecl = depth > 0 && !selectorLine && k < n && line[k] == ':' && c != ':' && c != '.' && c != '#'
                    val kind = when {
                        isDecl || (c == '$' ) -> Tok.PROPERTY
                        (depth == 0 || selectorLine) && (c == '.' || c == '#') -> Tok.TYPE
                        (depth == 0 || selectorLine) && c == ':' -> Tok.FUNCTION
                        (depth == 0 || selectorLine) && isIdentStart(c) -> Tok.TAG
                        k < n && line[k] == '(' -> Tok.FUNCTION
                        else -> 0
                    }
                    if (kind != 0) sink.span(i, j, kind)
                    i = j
                }
                else -> i++
            }
        }
        return (depth shl 1) or (if (inComment) 1 else 0)
    }

    // ---- JSON ----------------------------------------------------------------------------

    private fun lexJson(line: String, startState: Int, sink: SpanSink): Int {
        var state = startState
        var i = 0
        val n = line.length
        while (i < n) {
            if (state == 1) {
                val end = line.indexOf("*/", i)
                sink.span(i, if (end >= 0) end + 2 else n, Tok.COMMENT)
                if (end >= 0) { state = 0; i = end + 2 } else i = n
                continue
            }
            val c = line[i]
            when {
                c.isWhitespace() -> i++
                line.startsWith("//", i) -> { sink.span(i, n, Tok.COMMENT); i = n }
                line.startsWith("/*", i) -> {
                    val end = line.indexOf("*/", i + 2)
                    sink.span(i, if (end >= 0) end + 2 else n, Tok.COMMENT)
                    if (end >= 0) i = end + 2 else { state = 1; i = n }
                }
                c == '"' || c == '\'' -> {
                    val end = scanString(line, i, c)
                    var k = end
                    while (k < n && line[k] == ' ') k++
                    sink.span(i, end, if (k < n && line[k] == ':') Tok.PROPERTY else Tok.STRING)
                    i = end
                }
                c.isDigit() || (c == '-' && i + 1 < n && line[i + 1].isDigit()) -> { val end = scanNumber(line, if (c == '-') i + 1 else i); sink.span(i, end, Tok.NUMBER); i = end }
                isIdentStart(c) -> {
                    var j = i + 1
                    while (j < n && isIdentPart(line[j])) j++
                    val w = line.substring(i, j)
                    var k = j
                    while (k < n && line[k] == ' ') k++
                    if (k < n && line[k] == ':') sink.span(i, j, Tok.PROPERTY)
                    else if (w == "true" || w == "false" || w == "null") sink.span(i, j, Tok.CONSTANT)
                    i = j
                }
                else -> i++
            }
        }
        return state
    }

    // ---- YAML ----------------------------------------------------------------------------

    private val yamlKey = Regex("^(\\s*(?:-\\s+)*)((?:\"[^\"]*\"|'[^']*'|[^\\s#'\"\\-?\\[\\]{},&*!|>%@`][^#]*?|-[^\\s#][^#]*?))\\s*:(?=\\s|$)")

    // state 0 normal; >= 1000: inside block scalar whose parent indent is (state - 1000)
    private fun lexYaml(line: String, startState: Int, sink: SpanSink): Int {
        val n = line.length
        val indent = line.indexOfFirst { it != ' ' && it != '\t' }.let { if (it < 0) n else it }
        if (startState >= 1000) {
            val parent = startState - 1000
            if (indent >= n || indent > parent) { if (indent < n) sink.span(indent, n, Tok.STRING); return startState }
        }
        if (indent >= n) return 0
        val trimmed = line.substring(indent)
        if (trimmed.startsWith("#")) { sink.span(indent, n, Tok.COMMENT); return 0 }
        if (trimmed.startsWith("---") || trimmed.startsWith("...")) { sink.span(indent, minOf(n, indent + 3), Tok.KEYWORD); return 0 }
        var valueStart = indent
        val m = yamlKey.find(line)
        var dashEnd = indent
        // list markers
        var p = indent
        while (p < n && line[p] == '-' && (p + 1 >= n || line[p + 1] == ' ')) { sink.span(p, p + 1, Tok.OPERATOR); p++; while (p < n && line[p] == ' ') p++ }
        dashEnd = p
        if (m != null) {
            val keyStart = m.groups[2]!!.range.first
            val keyEnd = m.groups[2]!!.range.last + 1
            sink.span(keyStart, keyEnd, Tok.PROPERTY)
            valueStart = line.indexOf(':', keyEnd) + 1
        } else valueStart = dashEnd
        var i = valueStart
        var blockScalar = false
        while (i < n) {
            val c = line[i]
            when {
                c.isWhitespace() -> i++
                c == '#' && (i == 0 || line[i - 1].isWhitespace()) -> { sink.span(i, n, Tok.COMMENT); i = n }
                c == '"' || c == '\'' -> { val end = scanString(line, i, c); sink.span(i, end, Tok.STRING); i = end }
                (c == '&' || c == '*' || c == '!') -> { var j = i + 1; while (j < n && !line[j].isWhitespace() && line[j] !in ",]}") j++; sink.span(i, j, Tok.ANNOTATION); i = j }
                (c == '|' || c == '>') && line.substring(i).trim().let { it.length <= 3 && it.all { ch -> ch in "|>+-0123456789" } } -> { sink.span(i, n, Tok.OPERATOR); blockScalar = true; i = n }
                c.isDigit() || (c == '-' && i + 1 < n && line[i + 1].isDigit()) -> {
                    var j = i + 1
                    while (j < n && (line[j].isLetterOrDigit() || line[j] == '.' || line[j] == '_' || line[j] == ':' || line[j] == '-')) j++
                    val token = line.substring(i, j)
                    if (token.toDoubleOrNull() != null || token.startsWith("0x")) sink.span(i, j, Tok.NUMBER)
                    i = j
                }
                isIdentStart(c) || c == '~' -> {
                    var j = i + 1
                    while (j < n && !line[j].isWhitespace() && line[j] !in ",]}:") j++
                    val w = line.substring(i, j).lowercase()
                    if (w in setOf("true", "false", "null", "~", "yes", "no", "on", "off")) sink.span(i, j, Tok.CONSTANT)
                    i = j
                }
                else -> i++
            }
        }
        return if (blockScalar) 1000 + indent else 0
    }

    // ---- INI / TOML / properties ---------------------------------------------------------

    private fun lexIni(line: String, startState: Int, sink: SpanSink): Int {
        var state = startState
        val n = line.length
        if (state == 20 || state == 21) {
            val q = if (state == 20) "\"\"\"" else "'''"
            val end = line.indexOf(q)
            sink.span(0, if (end >= 0) end + 3 else n, Tok.STRING)
            return if (end >= 0) 0 else state
        }
        val trimmedStart = line.indexOfFirst { !it.isWhitespace() }
        if (trimmedStart < 0) return 0
        val t = line.substring(trimmedStart)
        for (lc in spec.lineComments) if (t.startsWith(lc)) { sink.span(trimmedStart, n, Tok.COMMENT); return 0 }
        if (t.startsWith("[")) {
            val end = t.indexOf(']').let { if (it < 0) t.length else if (t.startsWith("[[") && t.length > it + 1 && t[it + 1] == ']') it + 2 else it + 1 }
            sink.span(trimmedStart, trimmedStart + end, Tok.TYPE)
            return 0
        }
        val sep = Regex("[=:]").find(line, trimmedStart)
        var i = trimmedStart
        if (sep != null && spec.name != "ignore" && spec.name != "requirements") {
            sink.span(trimmedStart, sep.range.first, Tok.PROPERTY)
            i = sep.range.last + 1
        }
        while (i < n) {
            val c = line[i]
            when {
                c.isWhitespace() -> i++
                spec.lineComments.any { it.length == 1 && it[0] == c } && (i == 0 || line[i - 1].isWhitespace()) && spec.name != "properties" -> { sink.span(i, n, Tok.COMMENT); i = n }
                (c == '"' || c == '\'') && line.startsWith("$c$c$c", i) && spec.name == "toml" -> {
                    val q = "$c$c$c"
                    val end = line.indexOf(q, i + 3)
                    sink.span(i, if (end >= 0) end + 3 else n, Tok.STRING)
                    if (end < 0) return if (c == '"') 20 else 21
                    i = end + 3
                }
                c == '"' || c == '\'' -> { val end = scanString(line, i, c); sink.span(i, end, Tok.STRING); i = end }
                c.isDigit() || (c == '-' && i + 1 < n && line[i + 1].isDigit()) -> { val end = scanNumber(line, if (c == '-') i + 1 else i); sink.span(i, end, Tok.NUMBER); i = end }
                isIdentStart(c) -> {
                    var j = i + 1
                    while (j < n && (isIdentPart(line[j]) || line[j] == '.' || line[j] == '-')) j++
                    val w = line.substring(i, j).lowercase()
                    if (w == "true" || w == "false" || w == "yes" || w == "no" || w == "on" || w == "off") sink.span(i, j, Tok.CONSTANT)
                    i = j
                }
                else -> i++
            }
        }
        return state
    }

    // ---- LaTeX ----------------------------------------------------------------------------

    private fun lexLatex(line: String, startState: Int, sink: SpanSink): Int {
        var state = startState // 40 = inside $$ math
        var i = 0
        val n = line.length
        while (i < n) {
            if (state == 40) {
                val end = line.indexOf("$$", i)
                sink.span(i, if (end >= 0) end + 2 else n, Tok.NUMBER)
                if (end >= 0) { state = 0; i = end + 2 } else i = n
                continue
            }
            val c = line[i]
            when {
                c == '%' -> { sink.span(i, n, Tok.COMMENT); i = n }
                c == '\\' -> {
                    if (i + 1 < n && !line[i + 1].isLetter()) {
                        sink.span(i, i + 2, Tok.OPERATOR); i += 2
                    } else {
                        var j = i + 1
                        while (j < n && line[j].isLetter()) j++
                        if (j < n && line[j] == '*') j++
                        val cmd = line.substring(i + 1, j).trimEnd('*')
                        sink.span(i, j, Tok.KEYWORD)
                        i = j
                        if ((cmd == "begin" || cmd == "end" || cmd == "documentclass" || cmd == "usepackage") && i < n && line[i] == '{') {
                            val close = line.indexOf('}', i)
                            if (close > 0) { sink.span(i + 1, close, Tok.TYPE); i = close + 1 }
                        } else if (cmd in setOf("label", "ref", "eqref", "pageref", "cite", "citep", "citet", "input", "include", "includegraphics", "autoref", "cref")) {
                            while (i < n && line[i] == '[') { val rb = line.indexOf(']', i); if (rb < 0) break; i = rb + 1 }
                            if (i < n && line[i] == '{') {
                                val close = line.indexOf('}', i)
                                if (close > 0) { sink.span(i + 1, close, Tok.ANNOTATION); i = close + 1 }
                            }
                        }
                    }
                }
                c == '$' -> {
                    if (line.startsWith("$$", i)) {
                        val end = line.indexOf("$$", i + 2)
                        sink.span(i, if (end >= 0) end + 2 else n, Tok.NUMBER)
                        if (end < 0) { state = 40; i = n } else i = end + 2
                    } else {
                        var end = i + 1
                        while (end < n && !(line[end] == '$' && line[end - 1] != '\\')) end++
                        sink.span(i, minOf(end + 1, n), Tok.NUMBER)
                        i = minOf(end + 1, n)
                    }
                }
                c == '&' -> { sink.span(i, i + 1, Tok.OPERATOR); i++ }
                else -> i++
            }
        }
        return state
    }

    private fun lexBibtex(line: String, sink: SpanSink) {
        val n = line.length
        val t = line.trimStart()
        val ind = n - t.length
        if (t.startsWith("%")) { sink.span(ind, n, Tok.COMMENT); return }
        if (t.startsWith("@")) {
            var j = ind + 1
            while (j < n && line[j].isLetter()) j++
            sink.span(ind, j, Tok.KEYWORD)
            val brace = line.indexOf('{', j)
            if (brace >= 0) {
                val comma = line.indexOf(',', brace)
                if (comma > brace) sink.span(brace + 1, comma, Tok.ANNOTATION)
            }
            return
        }
        val eq = line.indexOf('=')
        if (eq > 0 && line.substring(0, eq).isNotBlank()) {
            sink.span(ind, eq.let { var e = it; while (e > ind && line[e - 1] == ' ') e--; e }, Tok.PROPERTY)
            val v = line.indexOfFirst { it == '{' || it == '"' }
            if (v > eq) sink.span(v, n, Tok.STRING)
        }
    }

    // ---- Markdown source ------------------------------------------------------------------

    private fun lexMarkdown(line: String, startState: Int, sink: SpanSink): Int {
        val n = line.length
        val t = line.trimStart()
        val ind = n - t.length
        if (startState == 50) {
            sink.span(0, n, Tok.STRING)
            return if (t.startsWith("```") || t.startsWith("~~~")) 0 else 50
        }
        if (t.startsWith("```") || t.startsWith("~~~")) { sink.span(0, n, Tok.STRING); return 50 }
        if (t.startsWith("#")) { val hashes = t.takeWhile { it == '#' }.length; if (hashes in 1..6 && (t.length == hashes || t[hashes] == ' ')) { sink.span(ind, n, Tok.HEADING); return 0 } }
        if (t.startsWith(">")) sink.span(ind, ind + 1, Tok.ANNOTATION)
        if (t.matches(Regex("([-*_]\\s*){3,}"))) { sink.span(0, n, Tok.COMMENT); return 0 }
        val marker = Regex("^(\\s*)([-*+]|\\d+[.)])\\s").find(line)
        if (marker != null) sink.span(marker.groups[2]!!.range.first, marker.groups[2]!!.range.last + 1, Tok.OPERATOR)
        var i = 0
        while (i < n) {
            val c = line[i]
            when {
                c == '`' -> { val end = line.indexOf('`', i + 1); if (end > 0) { sink.span(i, end + 1, Tok.STRING); i = end + 1 } else i++ }
                (c == '*' || c == '_') && i + 1 < n && line[i + 1] == c -> { val end = line.indexOf("$c$c", i + 2); if (end > 0) { sink.span(i, end + 2, Tok.EMPHASIS); i = end + 2 } else i += 2 }
                c == '[' -> {
                    val close = line.indexOf("](", i)
                    val end = if (close > 0) line.indexOf(')', close) else -1
                    if (end > 0) { sink.span(i, end + 1, Tok.TAG); i = end + 1 } else i++
                }
                else -> i++
            }
        }
        return 0
    }

    // ---- logs, subtitles, diffs ------------------------------------------------------------

    private val logTimestamp = Regex("\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(?:[.,]\\d+)?(?:Z|[+-]\\d{2}:?\\d{2})?|\\b\\d{2}:\\d{2}:\\d{2}(?:[.,]\\d+)?\\b|\\b\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d+")
    private val logLevels = Regex("\\b(FATAL|CRITICAL|SEVERE|ERROR|Exception|Error|WARN(?:ING)?|NOTICE|INFO|DEBUG|TRACE|VERBOSE)\\b")

    private fun lexLog(line: String, sink: SpanSink) {
        if (line.startsWith("\tat ") || line.startsWith("    at ")) { sink.span(0, line.length, Tok.COMMENT); return }
        for (m in logTimestamp.findAll(line)) sink.span(m.range.first, m.range.last + 1, Tok.NUMBER)
        for (m in logLevels.findAll(line)) {
            val kind = when (m.value.uppercase()) {
                "FATAL", "CRITICAL", "SEVERE", "ERROR", "EXCEPTION" -> Tok.ERROR
                "WARN", "WARNING", "NOTICE" -> Tok.WARN
                "INFO" -> Tok.INFO
                else -> Tok.COMMENT
            }
            sink.span(m.range.first, m.range.last + 1, kind)
        }
    }

    private fun lexSubtitle(line: String, sink: SpanSink) {
        val n = line.length
        if (line.contains("-->")) { sink.span(0, n, Tok.NUMBER); return }
        if (line.isNotEmpty() && line.all { it.isDigit() }) { sink.span(0, n, Tok.NUMBER); return }
        if (line.startsWith("[") && line.endsWith("]")) { sink.span(0, n, Tok.TYPE); return }
        if (line.startsWith("Dialogue:") || line.startsWith("Style:") || line.startsWith("Format:")) sink.span(0, line.indexOf(':') + 1, Tok.KEYWORD)
        var i = 0
        while (i < n) {
            val c = line[i]
            if (c == '<') { val e = line.indexOf('>', i); if (e > 0) { sink.span(i, e + 1, Tok.TAG); i = e + 1; continue } }
            if (c == '{') { val e = line.indexOf('}', i); if (e > 0) { sink.span(i, e + 1, Tok.ANNOTATION); i = e + 1; continue } }
            i++
        }
    }

    private fun lexDiff(line: String, sink: SpanSink) {
        val n = line.length
        when {
            line.startsWith("+++") || line.startsWith("---") || line.startsWith("diff ") || line.startsWith("index ") -> sink.span(0, n, Tok.KEYWORD)
            line.startsWith("@@") -> sink.span(0, n, Tok.TAG)
            line.startsWith("+") -> sink.span(0, n, Tok.ADDED)
            line.startsWith("-") -> sink.span(0, n, Tok.REMOVED)
        }
    }
}
