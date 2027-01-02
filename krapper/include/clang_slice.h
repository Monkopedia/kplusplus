// Include guard required: the generated wrapper includes this header both directly and
// through each KrapperForce_*.h (via differently-spelled relative paths, so #pragma once
// can't be trusted to dedupe) — without a guard the inline kppbridge helper below is a
// same-TU redefinition. The clang/LLVM includes self-guard, which is why the header
// didn't need one before it carried a definition of its own.
#ifndef KPLUSPLUS_KRAPPER_PARSE_CLANG_SLICE_H_
#define KPLUSPLUS_KRAPPER_PARSE_CLANG_SLICE_H_

#include <clang/Frontend/ASTUnit.h>
#include <clang/AST/DeclCXX.h>
#include <clang/AST/DeclTemplate.h>
#include <clang/AST/ASTContext.h>
#include <clang/AST/RecursiveASTVisitor.h>
#include <clang/AST/Type.h>
#include <clang/Tooling/Tooling.h>
#include <clang/Lex/Lexer.h>
#include <clang/Basic/Diagnostic.h>
#include <clang/Basic/DiagnosticSema.h>
#include <clang/Basic/SourceManager.h>
#include <clang/Frontend/FrontendAction.h>
#include <clang/Sema/EnterExpressionEvaluationContext.h>
#include <clang/Sema/Initialization.h>
#include <clang/Sema/Lookup.h>
#include <clang/Sema/Overload.h>
#include <clang/Sema/Scope.h>
#include <clang/Sema/Sema.h>
#include <clang/Sema/SemaConsumer.h>
#include <clang/Sema/TemplateInstCallback.h>
#include <clang/Sema/Template.h>
#include <clang/Sema/TemplateDeduction.h>
#include <llvm/ADT/STLExtras.h>
#include <llvm/ADT/SmallPtrSet.h>
#include <llvm/ADT/SmallString.h>
#include <llvm/Support/FileSystem.h>

#include <algorithm>
#include <set>
#include <string>
#include <vector>

// brick-6 BRIDGE (#44, documented): the libclang front-end recovers a parameter default's
// VALUE as source text — ModelFactories.defaultValue tokenizes the default sub-expression
// cursor's extent and joins the spellings. The C++-AST equivalent is
// Lexer::getSourceText(CharSourceRange::getTokenRange(ParmVarDecl::getDefaultArgRange())),
// but binding that call through only() drags in clang::Lexer + clang::SourceManager +
// clang::LangOptions — three very large classes bound for ONE static call, each a likely
// source of APSInt-style operator/bitfield fixup discovery (a gap to close iteratively,
// recorded on #44). Until that surface is proven, this inline helper is the smallest
// bridge: one bound free function from an already-bound ParmVarDecl* to the exact text.
// hasDefaultArg() itself IS bound and stays the authoritative flag (ModelBuilder).
//
// String contract vs libclang: tokenSpellings().joinToString("") concatenates tokens with
// NO separator, while getSourceText preserves the source's inter-token whitespace. The
// two agree for every default written without internal spaces ("5", "-1", "RED",
// "nullptr", "Palette()"); a spaced default (`= Palette ( )`) diverges — Phase C
// normalizer entry: compare default values with whitespace stripped.
namespace kppbridge {
// Collector for the parse diagnostics the bridge below hands back to Kotlin (#224).
// Internal to the bridge — nothing here is bound; only kppbridge::lastParseDiagnostics is.
namespace detail {
class ParseDiagCollector : public clang::DiagnosticConsumer {
public:
    // Accumulated records in the wire format documented on lastParseDiagnostics().
    std::string records;
    // The same errors' locations, for ownsParseError (#257). Valid only against the
    // SourceManager of the parse that produced them, which is the AST the walk reads.
    std::vector<clang::SourceLocation> errorLocations;

    // Overrides DiagnosticConsumer::clear(), which zeroes the base tallies; keep that
    // behaviour and drop the previous parse's records with it.
    void clear() override {
        clang::DiagnosticConsumer::clear();
        records.clear();
        errorLocations.clear();
    }

    void HandleDiagnostic(clang::DiagnosticsEngine::Level level,
                          const clang::Diagnostic &info) override {
        // Keep the base class's error/warning tallies accurate for anything that reads them.
        clang::DiagnosticConsumer::HandleDiagnostic(level, info);
        if (level < clang::DiagnosticsEngine::Error) return;
        llvm::SmallString<256> text;
        info.FormatDiagnostic(text);
        std::string message(text.str());
        for (char &c : message) {
            if (c == '\n' || c == '\r' || c == '\t') c = ' ';
        }
        std::string loc;
        if (info.hasSourceManager() && info.getLocation().isValid()) {
            errorLocations.push_back(info.getLocation());
            clang::PresumedLoc presumed =
                info.getSourceManager().getPresumedLoc(info.getLocation());
            if (presumed.isValid() && presumed.getFilename()) {
                loc = std::string(presumed.getFilename()) + ":" +
                      std::to_string(presumed.getLine()) + ":" +
                      std::to_string(presumed.getColumn());
            }
        }
        records += (level == clang::DiagnosticsEngine::Fatal) ? "fatal" : "error";
        records += '\t';
        records += loc;
        records += '\t';
        records += message;
        records += '\n';
    }
};

// One collector per process, CLEARED at the start of every buildASTWithArgs. A run parses the
// root header plus one forcing TU per --instantiate, strictly one at a time on one thread, and
// the records are drained immediately after each parse returns — so "last parse" is
// unambiguous. A function-local static (not a namespace-scope object) so the header stays
// header-only across the TUs that include it.
inline ParseDiagCollector &parseDiagCollector() {
    static ParseDiagCollector instance;
    return instance;
}

// The last parse's include set, in the format lastParseIncludes() documents. Replaced, like
// the diagnostics above, by every buildASTWithArgs.
inline std::string &parseIncludes() {
    static std::string instance;
    return instance;
}

// Every on-disk file [unit]'s parse entered, by canonical path. The main file is the virtual
// buffer the code was parsed from, so it is not one.
inline std::string includedFiles(const clang::ASTUnit &unit) {
    const clang::SourceManager &sm = unit.getSourceManager();
    clang::OptionalFileEntryRef mainFile = sm.getFileEntryRefForID(sm.getMainFileID());
    std::string out;
    for (unsigned i = 0; i < sm.local_sloc_entry_size(); ++i) {
        const clang::SrcMgr::SLocEntry &entry = sm.getLocalSLocEntry(i);
        if (!entry.isFile()) continue;
        clang::OptionalFileEntryRef file = entry.getFile().getContentCache().OrigEntry;
        if (!file || (mainFile && *file == *mainFile)) continue;
        llvm::SmallString<256> path;
        if (llvm::sys::fs::real_path(file->getName(), path)) continue;
        out += path.str();
        out += '\n';
    }
    return out;
}

// Where [member] ends AS WRITTEN. Its AST range stops at the declarator when clang REJECTED
// the initializer or bit-field width — `int x = undeclared;`, `int a : undeclared;` and
// `static constexpr int k = undeclared;` lose it from the AST — so a variable or field runs on
// to its `;` (the first one outside brackets). A rejected BRACE initializer (`int a{undeclared};`)
// recovers as an expression with no location, leaving no AST end at all (#274); the scan then
// starts from the declarator's own end. Anything else's AST range is already its written
// extent.
//
// The scan follows the declaration's tokens as EXPANDED (#263): a macro argument continues
// where its parameter sits in the macro body, a body token in the macro's own #define line,
// and once that line ends, after the invocation. So a macro that supplies its own `;` ends
// the member there, and a `42;` after the invocation is not the member's. A `;` found in a
// macro body is returned as its location within that expansion, which is what lets
// ownsParseError order it against the errors.
inline clang::SourceLocation writtenEnd(const clang::Decl *member, const clang::SourceManager &sm,
                                        const clang::LangOptions &lang) {
    clang::SourceLocation end = member->getSourceRange().getEnd();
    if (!llvm::isa<clang::FieldDecl>(member) && !llvm::isa<clang::VarDecl>(member)) return end;
    if (end.isInvalid())
        end = llvm::cast<clang::DeclaratorDecl>(member)->DeclaratorDecl::getSourceRange().getEnd();
    int depth = 0;
    for (clang::SourceLocation at = end;;) {
        while (sm.isMacroArgExpansion(at)) at = sm.getImmediateExpansionRange(at).getBegin();
        // A body token's immediate spelling is its #define; a file token is its own.
        clang::SourceLocation spelled = sm.getImmediateSpellingLoc(at);
        if (sm.isWrittenInScratchSpace(spelled)) return end; // a pasted token: no text to scan
        auto [file, offset] = sm.getDecomposedLoc(spelled);
        bool invalid = false;
        llvm::StringRef text = sm.getBufferData(file, &invalid);
        if (invalid) return end;
        clang::Lexer lexer(sm.getLocForStartOfFile(file), lang, text.begin(),
                           text.begin() + offset, text.end());
        clang::Token token;
        lexer.LexFromRawLexer(token); // the token at `at` itself
        for (;;) {
            lexer.LexFromRawLexer(token);
            if (token.is(clang::tok::eof)) return end;
            if (at.isMacroID() && token.isAtStartOfLine()) break; // the #define line ended
            if (token.isOneOf(clang::tok::l_paren, clang::tok::l_square, clang::tok::l_brace)) {
                ++depth;
            } else if (token.isOneOf(clang::tok::r_paren, clang::tok::r_square,
                                     clang::tok::r_brace)) {
                if (depth-- == 0) return end; // the enclosing body closed: no `;` of its own
            } else if (token.is(clang::tok::semi) && depth == 0) {
                return at.getLocWithOffset(sm.getFileOffset(token.getLocation()) - offset);
            }
        }
        at = sm.getImmediateExpansionRange(at).getEnd(); // continue after the invocation
    }
}

// Within its written extent, is [loc] in [decl]'s own declarator? A field or variable written
// in a group (`int a = 1, b;`) shares its begin — the `int` — with its siblings, and through
// writtenEnd their `;`, so each one is cut down to its own declarator: from its name (the
// first keeps the shared specifiers) up to the next sibling's name. A `,` can't mark that
// boundary: `f<1, 2>()` has one inside a declarator. Locations compare in expanded order, as
// in ownsParseError.
inline bool inOwnDeclarator(const clang::Decl *decl, clang::SourceLocation loc,
                            const clang::SourceManager &sm) {
    if (!llvm::isa<clang::FieldDecl, clang::VarDecl>(decl)) return true;
    auto sharesBegin = [&](const clang::Decl *sibling) {
        return sibling && sibling->getBeginLoc() == decl->getBeginLoc();
    };
    const clang::Decl *next = decl->getNextDeclInContext();
    if (sharesBegin(next) && !sm.isBeforeInTranslationUnit(loc, next->getLocation())) return false;
    for (const clang::Decl *prev : decl->getLexicalDeclContext()->decls()) {
        if (prev->getNextDeclInContext() == decl)
            return !sharesBegin(prev) || !sm.isBeforeInTranslationUnit(loc, decl->getLocation());
    }
    return true;
}

// #257: does a parse error of the last parse belong to [decl] itself? It does when the error
// lies inside the declaration's written source range and outside every member's written
// extent: the INNERMOST declaration whose source holds an error owns it. That is what catches
// the shapes clang recovers without marking anything invalid — `enum E : Handle` (E keeps an
// `int` underlying type), `struct B : NotAThing` (the base specifier is dropped from the AST),
// any member clang discarded outright, and a field's rejected bit-field width (#263). An error
// inside a member (a nested record, a method's signature or body, a field's rejected
// initializer, a static_assert) is that member's, never the enclosing record's; an error
// between declarations belongs to no tag. A rejected enumerator value leaves the AST too, so
// it is the enum's — its values ARE it.
//
// "Inside" is judged in the order the tokens were EXPANDED (isBeforeInTranslationUnit on the
// raw locations), not on spelling or expansion locations alone (#263). Spelling order would
// charge an error to wherever a macro's text is written; expansion locations collapse a
// whole macro expansion onto its invocation, so in `DECLARE_BAD(MB)` (a macro that expands
// to all of `struct MB : NotAThing { int m(); };`) every member seemed to hold the bad base.
// Expanded order places an error at its invocation first and then at its position inside the
// expansion: the base comes before `int m()`, and a macro defined in one record but expanded
// in another charges the record that expands it.
inline bool ownsParseError(const clang::Decl *decl) {
    const std::vector<clang::SourceLocation> &errors = parseDiagCollector().errorLocations;
    if (errors.empty()) return false;
    const clang::SourceManager &sm = decl->getASTContext().getSourceManager();
    const clang::LangOptions &lang = decl->getASTContext().getLangOpts();
    auto holds = [&](const clang::Decl *holder, clang::SourceLocation loc) {
        clang::SourceLocation begin = holder->getBeginLoc();
        clang::SourceLocation end = writtenEnd(holder, sm, lang);
        return begin.isValid() && end.isValid() && !sm.isBeforeInTranslationUnit(loc, begin) &&
               !sm.isBeforeInTranslationUnit(end, loc) &&
               inOwnDeclarator(holder, loc, sm);
    };
    // A record's or enum's members; a field or variable has none.
    const auto *context = llvm::dyn_cast<clang::DeclContext>(decl);
    auto inMember = [&](clang::SourceLocation error) {
        return context && llvm::any_of(context->decls(), [&](const clang::Decl *member) {
                   return !member->isImplicit() && holds(member, error);
               });
    };
    return llvm::any_of(errors, [&](clang::SourceLocation error) {
        return holds(decl, error) && !inMember(error);
    });
}

// Clang's invalid flag, or for a tag type a parse error it owns (judged on the definition,
// the redeclaration whose range spans the body and bases).
inline bool isErrorRecovered(const clang::Decl *decl) {
    if (decl->isInvalidDecl()) return true;
    const auto *tag = llvm::dyn_cast<clang::TagDecl>(decl);
    if (!tag) return false;
    const clang::TagDecl *definition = tag->getDefinition();
    return ownsParseError(definition ? definition : tag);
}

// The walk behind kppbridge::reachesRecoveredDecl (#252). Clang's own RecursiveASTVisitor does
// the structural part, so every type node that contains another type is covered BY
// CONSTRUCTION rather than by a hand list: pointer / reference / member-pointer (pointee AND
// class), function prototypes (return + each parameter, through the ParenType of `(*)(...)`),
// every array kind's element, template-specialization arguments, and the qualified /
// attributed / decltype / typeof / using wrappers. Walking the TypeLoc (not just the type)
// also traverses the parameter DECLS inside a function declarator, which is where clang puts
// the invalid flag for `typedef void (*Cb)(Handle)` — the typedef stays valid and its type is
// a plain `void (*)(int)`, so no type-only walk could see it.
//
// The one step RecursiveASTVisitor does not take is INTO a typedef (it visits a TypedefType
// leaf without descending to the alias's own declarator), and clang marks only the typedef it
// could not read invalid, never its users; followAlias adds that step. A tag type stops the
// walk (a record's members are its own declarations, checked where the record is walked) —
// only the tag itself counts (isErrorRecovered: `f(E)` over `enum E : Handle` drops with E). Template instantiations are not entered: a use like
// `Box<H>` is judged by its written arguments.
class InvalidDeclFinder : public clang::RecursiveASTVisitor<InvalidDeclFinder> {
public:
    bool found = false;

    bool shouldVisitTemplateInstantiations() const { return false; }

    // Any declaration met inside the declarator: a parameter of a function type, most often.
    bool VisitDecl(clang::Decl *decl) { return check(decl); }

    bool VisitTagType(clang::TagType *type) { return check(type->getDecl()); }

    bool VisitTypedefType(clang::TypedefType *type) { return followAlias(type->getDecl()); }

private:
    llvm::SmallPtrSet<const clang::Decl *, 8> followed;

    bool check(const clang::Decl *decl) {
        if (decl && isErrorRecovered(decl)) found = true;
        return !found; // false aborts the traversal: one invalid decl is the answer
    }

    bool followAlias(clang::TypedefNameDecl *alias) {
        if (!alias || !followed.insert(alias).second) return true;
        if (!check(alias)) return false;
        if (clang::TypeSourceInfo *info = alias->getTypeSourceInfo())
            return TraverseTypeLoc(info->getTypeLoc());
        return TraverseType(alias->getUnderlyingType());
    }
};
} // namespace detail

// brick-3 BRIDGE (#45, instantiation forcing): the forcing-parse fixture #includes std
// headers (<vector>), which clang::tooling can only resolve with real driver arguments —
// at minimum `-resource-dir` (the tool name "clang-tool" defeats the relative resource-dir
// computation) and the language standard. The bound `buildASTFromCode(code, filename)`
// overload takes no args, and the args-taking overload's `const std::vector<std::string>&`
// parameter is not a bindable surface yet (the std::vector<std::string> instantiation +
// the by-value-vector marshalling). Until it is, this inline helper is the smallest
// bridge: args arrive '\n'-joined in one string (no escaping — driver args never contain
// newlines), and the returned ASTUnit* transfers ownership via .release(), exactly the
// raw-pointer contract the unique_ptr-return rewrite gives the bound buildASTFromCode.
inline clang::ASTUnit *buildASTWithArgs(const char *code, const char *filename,
                                        const char *joinedArgs) {
    std::vector<std::string> args;
    std::string current;
    for (const char *c = joinedArgs; *c; ++c) {
        if (*c == '\n') {
            if (!current.empty()) args.push_back(current);
            current.clear();
        } else {
            current.push_back(*c);
        }
    }
    if (!current.empty()) args.push_back(current);
    // The parse's own error diagnostics are COLLECTED (see lastParseDiagnostics below)
    // rather than printed and forgotten: passing the collector as the DiagnosticConsumer
    // is what lets --strict-diagnostics be a real gate. Everything before it is
    // buildASTFromCodeWithArgs' own default argument, respelled because C++ has no way to
    // skip to the last parameter.
    detail::parseDiagCollector().clear();
    std::unique_ptr<clang::ASTUnit> unit = clang::tooling::buildASTFromCodeWithArgs(
        code, args, filename, "clang-tool", std::make_shared<clang::PCHContainerOperations>(),
        clang::tooling::getClangStripDependencyFileAdjuster(),
        clang::tooling::FileContentMappings(), &detail::parseDiagCollector());
    detail::parseIncludes() = unit ? detail::includedFiles(*unit) : std::string();
    return unit.release();
}

// #297 BRIDGE: the files the most recent buildASTWithArgs call opened, one canonical path per
// line (a file entered twice is listed twice), so a build can re-run when a header the parse
// reached only transitively changes. Read off the ASTUnit's SourceManager, which is no bindable
// surface, hence the same one-string shape as lastParseDiagnostics below.
inline std::string lastParseIncludes() { return detail::parseIncludes(); }

// #224 BRIDGE: the ERROR-severity diagnostics of the most recent buildASTWithArgs call.
//
// With the default `DiagConsumer = nullptr`, clang::tooling prints every parse error through
// a TextDiagnosticPrinter to stderr and the tool keeps whatever AST clang recovered — so the
// generator cannot tell a clean parse from one that lost half a class to a bad include, and
// --strict-diagnostics had nothing to read. DiagnosticsEngine / clang::Diagnostic /
// PresumedLoc are not bindable surfaces (they drag in SourceManager and most of Basic/), so
// the collection happens C++-side and the result comes back as ONE string, in the same
// "smallest bridge" shape as declLocation above.
//
// WIRE FORMAT — one record per line, `severity \t file:line:col \t message`:
//   * severity is `fatal` or `error` (warnings and notes are the front-end's normal noise
//     and are not collected);
//   * the location is EMPTY when the diagnostic has none — a command-line-level or
//     otherwise unattributable error, which the Kotlin side treats as un-recoverable;
//   * tabs and newlines inside a message are folded to spaces so the framing holds.
// Decoded by com.monkopedia.krapper.generator.decodeParseDiagnostics.
inline std::string lastParseDiagnostics() { return detail::parseDiagCollector().records; }

namespace detail {
// #383: what using a declaration makes clang instantiate or define, one step: for a function, what
// its exception specification, body and member initializers call, construct, destroy, read the
// default initializer of or pass the default argument of, with, for a constructor or destructor,
// the destructors of its class's bases and fields and, for a constructor of a polymorphic class,
// its virtual functions (the vtable it stores); for a field, what its default member initializer
// uses; for a parameter, what its default argument uses.
class DirectUses : public clang::RecursiveASTVisitor<DirectUses> {
  public:
    llvm::SmallVector<const clang::Decl *, 16> uses;

    bool shouldVisitImplicitCode() const { return true; }
    bool shouldVisitTemplateInstantiations() const { return true; }

    void of(const clang::Decl *decl) {
        if (const auto *field = llvm::dyn_cast<clang::FieldDecl>(decl)) {
            TraverseStmt(field->getInClassInitializer());
            return;
        }
        if (const auto *param = llvm::dyn_cast<clang::ParmVarDecl>(decl)) {
            if (param->hasDefaultArg() && !param->hasUninstantiatedDefaultArg() &&
                !param->hasUnparsedDefaultArg())
                TraverseStmt(const_cast<clang::ParmVarDecl *>(param)->getDefaultArg());
            return;
        }
        const auto *function = llvm::dyn_cast<clang::FunctionDecl>(decl);
        if (!function) return;
        if (const auto *proto = function->getType()->getAs<clang::FunctionProtoType>())
            TraverseStmt(proto->getNoexceptExpr());
        if (const clang::FunctionDecl *definition = function->getDefinition())
            TraverseStmt(definition->getBody());
        const auto *record = llvm::dyn_cast<clang::CXXRecordDecl>(function->getParent());
        if (!record || !llvm::isa<clang::CXXConstructorDecl, clang::CXXDestructorDecl>(function))
            return;
        if (const auto *constructor = llvm::dyn_cast<clang::CXXConstructorDecl>(function)) {
            for (const clang::CXXCtorInitializer *init : constructor->inits())
                TraverseStmt(init->getInit());
            if (record->isDynamicClass())
                for (const clang::CXXMethodDecl *method : record->methods())
                    if (method->isVirtual()) use(method);
        }
        for (const clang::CXXBaseSpecifier &base : record->bases()) destroys(base.getType());
        for (const clang::FieldDecl *field : record->fields()) destroys(field->getType());
    }

    bool VisitDeclRefExpr(clang::DeclRefExpr *expr) { return use(expr->getDecl()); }
    bool VisitMemberExpr(clang::MemberExpr *expr) { return use(expr->getMemberDecl()); }
    bool VisitCXXConstructExpr(clang::CXXConstructExpr *expr) {
        return use(expr->getConstructor());
    }
    bool VisitCXXDefaultInitExpr(clang::CXXDefaultInitExpr *expr) { return use(expr->getField()); }
    bool VisitCXXDefaultArgExpr(clang::CXXDefaultArgExpr *expr) { return use(expr->getParam()); }
    bool VisitCXXNewExpr(clang::CXXNewExpr *expr) {
        return use(expr->getOperatorNew()) && use(expr->getOperatorDelete());
    }
    bool VisitCXXDeleteExpr(clang::CXXDeleteExpr *expr) {
        return use(expr->getOperatorDelete()) && destroys(expr->getDestroyedType());
    }
    bool VisitCXXBindTemporaryExpr(clang::CXXBindTemporaryExpr *expr) {
        return use(expr->getTemporary()->getDestructor());
    }
    bool VisitVarDecl(clang::VarDecl *variable) { return destroys(variable->getType()); }

  private:
    bool use(const clang::Decl *decl) {
        if (llvm::isa_and_nonnull<clang::FunctionDecl, clang::FieldDecl, clang::ParmVarDecl>(decl))
            uses.push_back(decl->getCanonicalDecl());
        return true;
    }

    bool destroys(clang::QualType type) {
        if (type.isNull() || type->isReferenceType()) return true;
        const auto *record = type->getBaseElementTypeUnsafe()->getAsCXXRecordDecl();
        const clang::CXXRecordDecl *definition = record ? record->getDefinition() : nullptr;
        return !definition || use(definition->getDestructor());
    }
};

// #383: whether [decl] is left ill-formed: invalid, or holding an expression clang could not
// build or needing a class an error left invalid to be complete (what is left of a use of a
// declaration an earlier error made invalid, which reports nothing more). Only what needs the
// class complete counts: a value of it (a prvalue, a variable), `sizeof`/`alignof` of it, a
// `new` of it. A pointer or reference to it, or a template argument naming it, does not.
inline bool leftIllFormed(const clang::Decl *decl) {
    struct FindsErrors : clang::RecursiveASTVisitor<FindsErrors> {
        bool found = false;
        bool shouldVisitImplicitCode() const { return true; }
        bool VisitExpr(clang::Expr *expr) {
            return !(found = expr->containsErrors() ||
                             (expr->isPRValue() && invalid(expr->getType())));
        }
        bool VisitVarDecl(clang::VarDecl *variable) {
            return !(found = invalid(variable->getType()));
        }
        bool VisitUnaryExprOrTypeTraitExpr(clang::UnaryExprOrTypeTraitExpr *expr) {
            return !(found = invalid(expr->getTypeOfArgument()));
        }
        bool VisitCXXNewExpr(clang::CXXNewExpr *expr) {
            return !(found = invalid(expr->getAllocatedType()));
        }
        // Whether [type] is a class (or an array of one) an error left invalid.
        static bool invalid(clang::QualType type) {
            if (type.isNull() || type->isReferenceType()) return false;
            const auto *record = type->getBaseElementTypeUnsafe()->getAsCXXRecordDecl();
            return record && record->isInvalidDecl();
        }
        bool in(const clang::Stmt *stmt) {
            TraverseStmt(const_cast<clang::Stmt *>(stmt));
            return found;
        }
    };
    if (decl->isInvalidDecl()) return true;
    if (const auto *field = llvm::dyn_cast<clang::FieldDecl>(decl))
        return FindsErrors().in(field->getInClassInitializer());
    if (const auto *param = llvm::dyn_cast<clang::ParmVarDecl>(decl))
        return param->hasDefaultArg() && !param->hasUninstantiatedDefaultArg() &&
               !param->hasUnparsedDefaultArg() && FindsErrors().in(param->getDefaultArg());
    const auto *function = llvm::dyn_cast<clang::FunctionDecl>(decl);
    const clang::FunctionDecl *definition = function ? function->getDefinition() : nullptr;
    return definition &&
           (definition->isInvalidDecl() || FindsErrors().in(definition->getBody()));
}

// #383: each error of a compile, with where it is reported, what was being instantiated or
// defined when it was (the entity of each context under way: the function, initializer or
// argument it failed in, and what needed that), and the use that started each. Only an error
// clang reports while instantiating or defining a declaration of the headers is one a template's
// arguments can explain ([instantiating]); any other, such as one in the wrapper's own text, is
// a defect of the generated code and reaches no wrapper function, so it fails the run. Except a
// cast to a base that is ambiguous or inaccessible ([refusedUpcast]): the hierarchy explains it,
// and the model lacks the private bases that would tell beforehand (#520). (Not
// caught: a wrapper passing a header function template that deduces its arguments a wrong type
// fails instantiating it, as an ill-formed member would, so that defect would drop the
// function rather than fail the run. See #389.)
class InstantiationErrorCollector : public clang::DiagnosticConsumer {
  public:
    struct Error {
        std::string message;
        std::vector<clang::SourceLocation> locations;
        std::vector<const clang::Decl *> entities;
        bool instantiating = false;
        bool refusedUpcast = false;
    };
    std::vector<Error> errors;
    clang::Sema *sema = nullptr;
    std::vector<std::string> records;

    // A chain too deep is fatal to clang by default: it checks nothing after it, so the first
    // such chain would hide every other error, one per round. Recoverable, it would explore a
    // chain that branches (`BR<T>` holding `BR<W1<T>>` and `BR<W2<T>>`) as a tree, all 2^depth
    // of it. So the first [recoverableDepthErrors] are recoverable, then they are fatal again;
    // what that hides, the next round finds.
    static constexpr int recoverableDepthErrors = 4;
    int depthErrors = 0;

    void setDepthErrorsFatal(bool fatal) {
        sema->getDiagnostics().setSeverity(
            clang::diag::err_template_recursion_depth_exceeded,
            fatal ? clang::diag::Severity::Fatal : clang::diag::Severity::Error,
            clang::SourceLocation());
    }

    void HandleDiagnostic(clang::DiagnosticsEngine::Level level,
                          const clang::Diagnostic &info) override {
        DiagnosticConsumer::HandleDiagnostic(level, info);
        if (level < clang::DiagnosticsEngine::Error) return;
        if (info.getID() == clang::diag::err_template_recursion_depth_exceeded && sema &&
            ++depthErrors == recoverableDepthErrors)
            setDepthErrorsFatal(true);
        Error error;
        llvm::SmallString<256> message;
        info.FormatDiagnostic(message);
        error.message = message.str().str();
        error.locations.push_back(info.getLocation());
        error.refusedUpcast = info.getID() == clang::diag::err_ambiguous_derived_to_base_conv ||
                              info.getID() == clang::diag::err_upcast_to_inaccessible_base;
        if (sema && !sema->CodeSynthesisContexts.empty()) {
            for (const auto &active : sema->CodeSynthesisContexts) {
                error.locations.push_back(active.PointOfInstantiation);
                if (llvm::isa_and_nonnull<clang::FunctionDecl, clang::FieldDecl,
                                          clang::ParmVarDecl>(active.Entity))
                    error.entities.push_back(active.Entity->getCanonicalDecl());
            }
            const clang::Decl *innermost = sema->CodeSynthesisContexts.back().Entity;
            const clang::SourceManager &sources = sema->getSourceManager();
            error.instantiating =
                innermost &&
                !sources.isInMainFile(sources.getExpansionLoc(innermost->getLocation()));
        }
        errors.push_back(std::move(error));
    }

    // With the whole translation unit: one record per error and wrapper function (a function of
    // the main file) it is attributed to; an error that is neither
    // [Error.instantiating] nor [Error.refusedUpcast] is attributed to none. Clang instantiates a function a wrapper uses at the end of the
    // translation unit, from where the use is, which need not be in the wrapper (the destructor
    // of a member, used where the destructor of its class is implicitly defined), so an error is
    // attributed to the wrapper functions that hold a location of it, and to those that use an
    // entity of it, directly or through what that uses (DirectUses).
    //
    // Clang reports a declaration's failure once: a later use of it (a second member sizing the
    // same failed specialization) reports nothing, and is left ill-formed (leftIllFormed). So,
    // once an error is attributed, each wrapper function using a declaration of the headers so
    // left, and attributed to no error, is too, with a record of its own.
    void HandleTranslationUnit(clang::ASTContext &context) {
        const clang::SourceManager &sources = context.getSourceManager();
        MainFileFunctions wrappers(sources);
        wrappers.TraverseDecl(context.getTranslationUnitDecl());
        // The declarations each wrapper function reaches, with what uses each.
        llvm::DenseMap<const clang::Decl *, llvm::SmallVector<const clang::Decl *, 4>> users;
        llvm::SmallPtrSet<const clang::Decl *, 32> seen;
        std::vector<const clang::Decl *> reachable;
        for (const clang::FunctionDecl *wrapper : wrappers.functions) {
            if (seen.insert(wrapper->getCanonicalDecl()).second)
                reachable.push_back(wrapper->getCanonicalDecl());
        }
        for (size_t i = 0; i < reachable.size(); ++i) {
            DirectUses direct;
            direct.of(reachable[i]);
            for (const clang::Decl *used : direct.uses) {
                users[used].push_back(reachable[i]);
                if (seen.insert(used).second) reachable.push_back(used);
            }
        }
        // The wrapper functions using any of [entities], directly or not.
        auto usersOf = [&](const std::vector<const clang::Decl *> &entities) {
            std::set<std::string> found;
            llvm::SmallPtrSet<const clang::Decl *, 32> reached;
            reached.insert(entities.begin(), entities.end());
            std::vector<const clang::Decl *> walk(entities.begin(), entities.end());
            while (!walk.empty()) {
                const clang::Decl *decl = walk.back();
                walk.pop_back();
                if (wrappers.contains(decl))
                    found.insert(llvm::cast<clang::FunctionDecl>(decl)->getNameAsString());
                for (const clang::Decl *user : users.lookup(decl))
                    if (reached.insert(user).second) walk.push_back(user);
            }
            return found;
        };
        auto record = [&](const std::string &function, clang::SourceLocation at,
                          std::string text) {
            std::string position;
            clang::PresumedLoc presumed =
                at.isValid() ? sources.getPresumedLoc(at) : clang::PresumedLoc();
            if (presumed.isValid())
                position = std::string(presumed.getFilename()) + ":" +
                           std::to_string(presumed.getLine()) + ":" +
                           std::to_string(presumed.getColumn());
            std::replace(text.begin(), text.end(), '\t', ' ');
            std::replace(text.begin(), text.end(), '\n', ' ');
            records.push_back(function + "\t" + position + "\t" + text);
        };
        std::set<std::string> failed;
        for (const Error &error : errors) {
            std::set<std::string> attributed;
            if (error.instantiating || error.refusedUpcast) {
                attributed = usersOf(error.entities);
                for (clang::SourceLocation location : error.locations)
                    if (const clang::FunctionDecl *wrapper = wrappers.enclosing(location))
                        attributed.insert(wrapper->getNameAsString());
            }
            failed.insert(attributed.begin(), attributed.end());
            if (attributed.empty()) attributed.insert(std::string());
            for (const std::string &function : attributed)
                record(function, error.locations.front(), error.message);
        }
        if (failed.empty()) return;
        for (const clang::Decl *decl : reachable) {
            if (sources.isInMainFile(sources.getExpansionLoc(decl->getLocation())) ||
                !leftIllFormed(decl))
                continue;
            std::string name = llvm::cast<clang::NamedDecl>(decl)->getQualifiedNameAsString();
            for (const std::string &function : usersOf({decl}))
                if (!failed.count(function))
                    record(function, decl->getLocation(),
                           name + " is left ill-formed by an error reported for another use");
        }
    }

  private:
    // The functions defined in the main file, by their extent.
    class MainFileFunctions : public clang::RecursiveASTVisitor<MainFileFunctions> {
      public:
        explicit MainFileFunctions(const clang::SourceManager &sources) : sources(sources) {}
        std::vector<const clang::FunctionDecl *> functions;

        bool VisitFunctionDecl(clang::FunctionDecl *function) {
            if (function->doesThisDeclarationHaveABody() &&
                sources.isInMainFile(sources.getExpansionLoc(function->getLocation())))
                functions.push_back(function);
            return true;
        }

        bool contains(const clang::Decl *decl) const {
            return llvm::is_contained(functions, decl);
        }

        // The one whose extent holds [at], or null.
        const clang::FunctionDecl *enclosing(clang::SourceLocation at) const {
            if (at.isInvalid()) return nullptr;
            at = sources.getExpansionLoc(at);
            if (!sources.isInMainFile(at)) return nullptr;
            for (const clang::FunctionDecl *function : functions) {
                clang::SourceLocation begin = sources.getExpansionLoc(function->getBeginLoc());
                clang::SourceLocation end = sources.getExpansionLoc(function->getEndLoc());
                if (!sources.isBeforeInTranslationUnit(at, begin) &&
                    !sources.isBeforeInTranslationUnit(end, at))
                    return function;
            }
            return nullptr;
        }

      private:
        const clang::SourceManager &sources;
    };
};

// Hands the collector to the compile as its AST consumer, so it sees Sema and the finished
// translation unit.
class InstantiationErrorAction : public clang::ASTFrontendAction {
  public:
    explicit InstantiationErrorAction(InstantiationErrorCollector &collector)
        : collector(collector) {}
    std::unique_ptr<clang::ASTConsumer> CreateASTConsumer(clang::CompilerInstance &,
                                                          llvm::StringRef) override {
        struct Forward : clang::SemaConsumer {
            InstantiationErrorCollector &to;
            explicit Forward(InstantiationErrorCollector &to) : to(to) {}
            void InitializeSema(clang::Sema &sema) override {
                to.sema = &sema;
                to.setDepthErrorsFatal(false);
            }
            void ForgetSema() override { to.sema = nullptr; }
            void HandleTranslationUnit(clang::ASTContext &context) override {
                to.HandleTranslationUnit(context);
            }
        };
        return std::make_unique<Forward>(collector);
    }

  private:
    InstantiationErrorCollector &collector;
};
} // namespace detail

// #383 BRIDGE: the errors compiling the generated wrapper [filename] (on disk, with the
// '\n'-joined driver [joinedArgs]) gives, each with the wrapper function it is reached from.
// Clang instantiates a template's member function body, exception specification and the default
// member initializers a constructor reads only when one is used, which the header need not do;
// the wrapper's calls do, and one may be ill-formed for the arguments it is bound with. Sema's
// stack of what it was instantiating when the error was reported names the declarations it
// failed in; the wrapper functions using one, directly or through what they use, are the ones it
// is reached from (see InstantiationErrorCollector). An error raised outside any instantiation
// of the headers' declarations (the wrapper's own text) is reached from none. No limit on the
// errors: each must be seen.
//
// WIRE FORMAT: one record per line and wrapper function an error is reached from,
// `function \t file:line:col \t message`, sorted, so the order clang reports them in does not
// matter. The function is EMPTY for an error reached from none; the location is the error's own
// presumed position (for a function only left ill-formed, the declaration's), or empty. Tabs and
// newlines inside a message are folded to spaces.
inline std::string wrapperErrors(const char *filename, const char *joinedArgs) {
    std::vector<std::string> command{"clang-tool", "-fsyntax-only", "-ferror-limit=0"};
    std::string current;
    for (const char *c = joinedArgs; *c; ++c) {
        if (*c != '\n') {
            current.push_back(*c);
        } else if (!current.empty()) {
            command.push_back(current);
            current.clear();
        }
    }
    if (!current.empty()) command.push_back(current);
    command.push_back(filename);
    detail::InstantiationErrorCollector collector;
    llvm::IntrusiveRefCntPtr<clang::FileManager> files(
        new clang::FileManager(clang::FileSystemOptions()));
    clang::tooling::ToolInvocation invocation(
        command, std::make_unique<detail::InstantiationErrorAction>(collector), files.get());
    invocation.setDiagnosticConsumer(&collector);
    invocation.run();
    std::sort(collector.records.begin(), collector.records.end());
    collector.records.erase(std::unique(collector.records.begin(), collector.records.end()),
                            collector.records.end());
    std::string out;
    for (const std::string &record : collector.records) out += record + "\n";
    return out;
}

// brick-3 BRIDGE (#45, instantiation forcing): mirror libclang's GetTemplateArguments
// (CXType.cpp) — the template-argument read that PREFERS the sugared
// TemplateSpecializationType's WRITTEN arguments (so `std::vector<Item*>` carries ONE
// arg, not the canonical two with the defaulted allocator) and falls back to the
// canonical specialization decl's full list. The TST half also catches DEPENDENT
// specializations (`vector<_Tp, _Alloc>` inside the template's own member signatures),
// which have no canonical record at all. TemplateName / ArrayRef<TemplateArgument>
// aren't bindable surfaces yet, hence the bridge. False when [type] is not a template
// specialization. #418: a pack argument is expanded into its elements, so `Tpk<>`'s empty
// pack reads as no arguments and `Tpk<int, float>`'s as two, not one that is not a type.
inline bool templateArgs(const clang::QualType &type,
                         llvm::SmallVectorImpl<clang::TemplateArgument> &out) {
    if (type.isNull()) return false;
    llvm::ArrayRef<clang::TemplateArgument> args;
    if (const auto *spec = type->getAs<clang::TemplateSpecializationType>())
        args = spec->template_arguments();
    else if (const auto *decl = llvm::dyn_cast_or_null<clang::ClassTemplateSpecializationDecl>(
                 type->getAsCXXRecordDecl()))
        args = decl->getTemplateArgs().asArray();
    else
        return false;
    for (const clang::TemplateArgument &arg : args) {
        if (arg.getKind() == clang::TemplateArgument::Pack)
            out.append(arg.pack_begin(), arg.pack_end());
        else
            out.push_back(arg);
    }
    return true;
}

// -1 = not a template specialization.
inline int numTemplateArgs(const clang::QualType &type) {
    llvm::SmallVector<clang::TemplateArgument, 4> args;
    return templateArgs(type, args) ? (int)args.size() : -1;
}

// args[index] when it is a TYPE argument; a null QualType otherwise — mirroring
// clang_Type_getTemplateArgumentAsType's CXType_Invalid for value/template args,
// which TypeFactories drops via filterNotNull.
inline clang::QualType templateArgAsType(const clang::QualType &type, unsigned index) {
    llvm::SmallVector<clang::TemplateArgument, 4> args;
    if (templateArgs(type, args) && index < args.size() &&
        args[index].getKind() == clang::TemplateArgument::Type)
        return args[index].getAsType();
    return clang::QualType();
}

// #423: the pattern a pack expansion argument repeats once per element of its pack (`Ts *` in
// `Pk<Ts *...>`); a null QualType when [type] is no pack expansion. PackExpansionType declares
// no constructor of its own, so it is no bindable surface (like EnumType).
inline clang::QualType packExpansionPattern(const clang::QualType &type) {
    if (const auto *expansion = type->getAs<clang::PackExpansionType>())
        return expansion->getPattern();
    return clang::QualType();
}

// #332 BRIDGE: the partial specialization clang instantiated [spec] from (`Tm<T*>` for
// `Tm<int*>`), or null when it came from the primary template or is an explicit
// specialization. The choice is clang's partial ordering, made when it instantiated [spec];
// getSpecializedTemplateOrPartial returns a PointerUnion, which is no bindable surface.
inline const clang::CXXRecordDecl *
partialPattern(const clang::ClassTemplateSpecializationDecl *spec) {
    if (!spec || spec->isExplicitSpecialization()) return nullptr;
    return spec->getSpecializedTemplateOrPartial()
        .dyn_cast<clang::ClassTemplatePartialSpecializationDecl *>();
}

// Whether [type] can be bound by value — 0 when it can, 1 when it is incomplete (declared but
// never defined, or clang could not pick a definition: an undefined primary, ambiguous
// partials), 2 when clang marked its definition invalid (a failed instantiation such as a
// static_assert). Reads only what clang already concluded; it never asks Sema to complete it.
inline int bindableState(clang::QualType type) {
    const clang::TagDecl *tag = type->getAsTagDecl();
    const clang::TagDecl *definition = tag ? tag->getDefinition() : nullptr;
    if (definition && definition->isInvalidDecl()) return 2;
    return type->isIncompleteType() ? 1 : 0;
}

// Defined below, with truncatedInstantiation.
inline bool anyInCompletion(const clang::CXXRecordDecl *from,
                            llvm::function_ref<bool(const clang::CXXRecordDecl *)> visit,
                            bool dependentOnly);
// Defined below, with CutUseFinder.
inline bool droppedAssertNeedsCut(clang::Sema &sema, const clang::CXXRecordDecl *record);

// #371 BRIDGE: the template recursion depth PostParseSema allows, well below clang's default 1024.
inline unsigned postParseTemplateDepth() { return 128; }

// Sema asked to instantiate after the parse, with diagnostics suppressed for the guard's
// lifetime. The parse is over, so the Parser has deleted its scopes, but Sema::TUScope still
// points at the translation unit's: an instantiation that declares a builtin lazily (the
// `__builtin_trap` call DefaultVariadicArgumentPromotion builds for a non-POD variadic argument)
// pushes it onto that freed scope (#362). So a live scope for the translation unit stands in.
// A builtin declared through it stays declared after the guard: it is in the translation unit's
// DeclContext and in Sema's identifier resolver, like one the parse declared. Afterwards TUScope
// is null rather than the freed pointer, so a use outside a guard fails plainly.
//
// (#371) The guard also caps the template recursion depth at postParseTemplateDepth. With
// diagnostics suppressed clang does not stop at the depth limit, as the fatal error stops the
// parse: it carries on to the limit, and a chain whose every level re-derives one non-dependent
// base (`RB<T*> : Plain, RB<T**>`) costs about the cube of its depth, minutes at clang's 1024. A
// chain cut at the cap is the one truncatedInstantiation reports, or leaves invalid every record
// of the chain that holds it by value. The guard marks those (cutAtDepthLimit), so each one's
// drop gives the limit as its reason, whichever of the chain was asked for first. (#380) It marks
// every record whose instantiation was under way when the limit was reached as well, valid or
// not: clang leaves one valid that needs the chain only in an expression (`sizeof`, a
// `static_assert`), and the wrapper's compile still fails on it. (#404) So too every record under
// way when one completed that holds, by value, a record an earlier guard cut: a trait of such a
// holder (`is_trivially_copyable<BoxV<PV<T>>>`) fails to instantiate, and clang leaves only an
// empty RecoveryExpr where the needsCut walk would have found it. (#412) And every record under
// way when one completed that dropped, needing such a record, a `static_assert` its pattern has:
// a second holder of that trait finds it already instantiated, and its own instantiation keeps
// nothing of the assertion at all.
class PostParseSema {
  public:
    explicit PostParseSema(clang::ASTUnit *unit)
        : sema(unit->getSema()), diags(unit->getDiagnostics()),
          suppressed(diags.getSuppressAllDiagnostics()),
          scope(nullptr, clang::Scope::DeclScope, diags),
          // Sema reads the limit from the parse's LangOptions at every instantiation.
          langOpts(const_cast<clang::LangOptions &>(sema.getLangOpts())),
          parseDepth(langOpts.InstantiationDepth) {
        scope.setEntity(sema.getASTContext().getTranslationUnitDecl());
        sema.TUScope = &scope;
        diags.setSuppressAllDiagnostics(true);
        langOpts.InstantiationDepth = std::min(parseDepth, postParseTemplateDepth());
        sema.TemplateInstCallbacks.push_back(std::make_unique<DepthProbe>(sema));
        probe = static_cast<DepthProbe *>(sema.TemplateInstCallbacks.back().get());
    }
    ~PostParseSema() {
        clang::ASTContext &context = sema.getASTContext();
        bool limit = reachedDepthLimit();
        for (clang::Decl *record : probe->instantiated)
            if (((limit && (record->isInvalidDecl() || probe->atLimit.contains(record))) ||
                 probe->completingCut.contains(record)) &&
                !cutAtDepthLimit(record)) {
                mark(record);
                // The translation unit's mark says some record of it is cut.
                if (!anyCut(context)) mark(context.getTranslationUnitDecl());
            }
        sema.TemplateInstCallbacks.pop_back();
        langOpts.InstantiationDepth = parseDepth;
        diags.setSuppressAllDiagnostics(suppressed);
        sema.TUScope = nullptr;
    }
    clang::Sema &sema;

    // Whether a guard left [record] invalid after an instantiation within it reached the limit,
    // or (#380) was instantiating it when one did, or (#404) when one completed a holder of a
    // record cut before.
    static bool cutAtDepthLimit(const clang::Decl *record) {
        for (const auto *mark : record->getCanonicalDecl()->specific_attrs<clang::AnnotateAttr>())
            if (mark->getAnnotation() == depthLimitMark) return true;
        return false;
    }

    // Whether a guard has marked a record of [context]'s translation unit: until one has, no
    // record of it is cut, and the search for one can be skipped.
    static bool anyCut(const clang::ASTContext &context) {
        return cutAtDepthLimit(context.getTranslationUnitDecl());
    }

    // Whether an instantiation within the guard reached the depth limit: clang starts one while
    // at most the limit are under way, so one beyond it used the whole allowance. That one need
    // not have tried to go deeper (a chain exactly one past the limit fits), so a record left
    // invalid for another reason in the same guard is marked too; only the reason it is dropped
    // with depends on it.
    bool reachedDepthLimit() const { return probe->deepest > langOpts.InstantiationDepth; }

    // Whether what the guard's sema answers may rest on a template cut at the limit, now or before.
    bool mayBeCut() const { return reachedDepthLimit() || anyCut(sema.getASTContext()); }

  private:
    static constexpr const char *depthLimitMark = "kpp.template-depth-limit";

    void mark(clang::Decl *decl) {
        decl->addAttr(clang::AnnotateAttr::CreateImplicit(sema.getASTContext(), depthLimitMark,
                                                          nullptr, 0));
    }

    struct DepthProbe : clang::TemplateInstantiationCallback {
        // The callbacks are handed it const; droppedAssertNeedsCut substitutes with it.
        clang::Sema &sema;
        explicit DepthProbe(clang::Sema &sema) : sema(sema) {}
        size_t deepest = 0;
        // The records whose instantiation started, by their canonical decl.
        llvm::SmallVector<clang::Decl *, 16> instantiated;
        // (#380) Those under way when an instantiation reached the limit.
        llvm::SmallPtrSet<clang::Decl *, 16> atLimit;
        // (#404) Those under way when one completed holding a record an earlier guard cut, or
        // (#412) dropping a `static_assert` that needs one.
        llvm::SmallPtrSet<clang::Decl *, 16> completingCut;
        void initialize(const clang::Sema &) override {}
        void finalize(const clang::Sema &) override {}
        void atTemplateBegin(const clang::Sema &sema,
                             const clang::Sema::CodeSynthesisContext &context) override {
            size_t depth = sema.CodeSynthesisContexts.size() - sema.NonInstantiationEntries;
            deepest = std::max(deepest, depth);
            if (depth > sema.getLangOpts().InstantiationDepth)
                for (const auto &active : sema.CodeSynthesisContexts)
                    if (isRecordInstantiation(active))
                        atLimit.insert(active.Entity->getCanonicalDecl());
            if (isRecordInstantiation(context))
                instantiated.push_back(context.Entity->getCanonicalDecl());
        }
        static bool isRecordInstantiation(const clang::Sema::CodeSynthesisContext &context) {
            return context.Kind == clang::Sema::CodeSynthesisContext::TemplateInstantiation &&
                   llvm::isa_and_nonnull<clang::CXXRecordDecl>(context.Entity);
        }
        void atTemplateEnd(const clang::Sema &,
                           const clang::Sema::CodeSynthesisContext &context) override {
            if (!isRecordInstantiation(context) || !anyCut(sema.getASTContext())) return;
            const auto *record = llvm::cast<clang::CXXRecordDecl>(context.Entity);
            if (anyInCompletion(record, cutAtDepthLimit, false) ||
                droppedAssertNeedsCut(sema, record))
                for (const auto &active : sema.CodeSynthesisContexts)
                    if (isRecordInstantiation(active))
                        completingCut.insert(active.Entity->getCanonicalDecl());
        }
    };
    clang::DiagnosticsEngine &diags;
    bool suppressed;
    clang::Scope scope;
    clang::LangOptions &langOpts;
    unsigned parseDepth;
    DepthProbe *probe;
};

namespace detail {
// The walk behind needsCut (#380): a use among a record's own declarations, attributes included,
// of a record cut at the depth limit, by value (not through a pointer or reference): the operand
// of `sizeof`, `alignof`, `alignas` or a builtin type trait, the object of a member access, or a
// temporary. (#384) A template taking a cut record as an argument needs it only when its
// instantiation does: a class template specialization when its completion uses it (the trait
// behind `is_trivially_copyable<PV<T>>::value` was instantiated against the cut record's
// placeholder size as cleanly as a direct `sizeof`), a function or variable template
// specialization when its body or initializer does. A `Box<PV<T>>` that only holds a pointer, or
// one nothing completed, needs nothing; a function or variable not instantiated may be by the
// wrapper, so it counts. A member function's body is not instantiated with its class (#383: the
// wrapper may instantiate one), nor is a nested class, so of the one only the signature is walked
// and of the other nothing. (#413) A specialization named through a pointer or reference is not
// completed by that use, so its completion is not walked however complete another use left it.
class CutUseFinder : public clang::RecursiveASTVisitor<CutUseFinder> {
  public:
    bool found = false;

    // Whether [record] is cut, or its own declarations, attributes or bases use a cut record.
    bool needs(const clang::CXXRecordDecl *record) {
        if (PostParseSema::cutAtDepthLimit(record)) return found = true;
        for (clang::Attr *attr : record->attrs())
            if (!TraverseAttr(attr)) return true;
        for (const clang::CXXBaseSpecifier &base : record->bases())
            if (clang::TypeSourceInfo *info = base.getTypeSourceInfo())
                if (!TraverseTypeLoc(info->getTypeLoc())) return true;
        for (clang::Decl *member : record->decls())
            if (!TraverseDecl(member)) return true;
        return false;
    }

    // (#413) Whether the type being walked is named through a pointer or reference, or (#415) is
    // a member pointer, which completes neither its class nor its pointee (Itanium ABI). An
    // expression within it (an array bound, a `decltype`) is walked as any other.
    bool TraverseType(clang::QualType type, bool qualifier = true) {
        return walk(indirect || isIndirect(type),
                    [&] { return RecursiveASTVisitor::TraverseType(type, qualifier); });
    }
    bool TraverseTypeLoc(clang::TypeLoc loc, bool qualifier = true) {
        return walk(indirect || isIndirect(loc.getType()),
                    [&] { return RecursiveASTVisitor::TraverseTypeLoc(loc, qualifier); });
    }
    bool TraverseStmt(clang::Stmt *stmt, DataRecursionQueue *queue = nullptr) {
        return walk(false, [&] { return RecursiveASTVisitor::TraverseStmt(stmt, queue); });
    }

    bool TraverseDecl(clang::Decl *decl) {
        if (llvm::isa_and_nonnull<clang::CXXRecordDecl>(decl)) return true;
        if (auto *function = llvm::dyn_cast_or_null<clang::FunctionDecl>(decl)) {
            clang::TypeSourceInfo *info = function->getTypeSourceInfo();
            return !info || TraverseTypeLoc(info->getTypeLoc());
        }
        return RecursiveASTVisitor::TraverseDecl(decl);
    }

    bool VisitUnaryExprOrTypeTraitExpr(clang::UnaryExprOrTypeTraitExpr *expr) {
        return check(expr->getTypeOfArgument());
    }

    bool VisitTypeTraitExpr(clang::TypeTraitExpr *expr) {
        return llvm::all_of(expr->getArgs(),
                            [&](clang::TypeSourceInfo *arg) { return check(arg->getType()); });
    }

    bool VisitMemberExpr(clang::MemberExpr *expr) {
        clang::QualType base = expr->getBase()->getType();
        return check(expr->isArrow() ? base->getPointeeType() : base);
    }

    bool VisitExpr(clang::Expr *expr) { return !expr->isPRValue() || check(expr->getType()); }

    bool VisitAlignedAttr(clang::AlignedAttr *attr) {
        if (attr->isAlignmentExpr()) return TraverseStmt(attr->getAlignmentExpr());
        clang::TypeSourceInfo *type = attr->getAlignmentType();
        return !type || check(type->getType());
    }

    // A class template specialization, sugared (`is_trivially_copyable<PV<int>>` as written, or
    // through an alias) or not.
    bool VisitTemplateSpecializationType(clang::TemplateSpecializationType *type) {
        return checkClass(type->getAsCXXRecordDecl());
    }

    bool VisitRecordType(clang::RecordType *type) { return checkClass(type->getDecl()); }

    // A function or variable template's, written or deduced (`szf<PV<int>>()`,
    // `is_trivially_copyable_v<PV<int>>`).
    bool VisitDeclRefExpr(clang::DeclRefExpr *expr) {
        clang::ValueDecl *decl = expr->getDecl();
        if (auto *function = llvm::dyn_cast<clang::FunctionDecl>(decl))
            if (const clang::TemplateArgumentList *args = function->getTemplateSpecializationArgs())
                if (takesCut(function, args->asArray()))
                    return function->getBody() ? TraverseStmt(function->getBody())
                                               : !(found = true);
        if (auto *variable = llvm::dyn_cast<clang::VarTemplateSpecializationDecl>(decl))
            if (takesCut(variable, variable->getTemplateArgs().asArray()))
                return variable->getInit() ? TraverseStmt(variable->getInit()) : !(found = true);
        return true;
    }

  private:
    // The template specializations already asked, so a recursive one is asked once.
    llvm::SmallPtrSet<const clang::Decl *, 8> asked;
    bool indirect = false;

    static bool isIndirect(clang::QualType type) {
        return !type.isNull() &&
               (type->isPointerOrReferenceType() || type->isMemberPointerType());
    }

    bool walk(bool through, llvm::function_ref<bool()> traverse) {
        bool was = std::exchange(indirect, through);
        bool result = traverse();
        indirect = was;
        return result;
    }

    static bool isCut(clang::QualType type) {
        const auto *record =
            type.isNull() ? nullptr : type->getBaseElementTypeUnsafe()->getAsCXXRecordDecl();
        return record && PostParseSema::cutAtDepthLimit(record);
    }

    bool check(clang::QualType type) {
        if (isCut(type)) found = true;
        return !found; // false aborts the traversal: one use is the answer
    }

    static bool anyCutArgument(llvm::ArrayRef<clang::TemplateArgument> args) {
        return llvm::any_of(args, [](const clang::TemplateArgument &arg) {
            if (arg.getKind() == clang::TemplateArgument::Pack)
                return anyCutArgument(arg.pack_elements());
            return arg.getKind() == clang::TemplateArgument::Type && isCut(arg.getAsType());
        });
    }

    // Whether [specialization], not asked before, takes a cut record as an argument.
    bool takesCut(const clang::Decl *specialization, llvm::ArrayRef<clang::TemplateArgument> args) {
        return anyCutArgument(args) && asked.insert(specialization).second;
    }

    bool checkClass(const clang::Decl *decl) {
        if (indirect) return true;
        const auto *spec = llvm::dyn_cast_or_null<clang::ClassTemplateSpecializationDecl>(decl);
        if (spec && takesCut(spec, spec->getTemplateArgs().asArray()))
            anyInCompletion(spec, [&](const clang::CXXRecordDecl *record) { return needs(record); },
                            false);
        return !found;
    }
};

// droppedAssertNeedsCut's walk: CutUseFinder's, of each type a pattern's expression names, once
// substituted with an instantiation's arguments. (#415) A type holding an unexpanded pack
// (`is_trivially_copyable<BoxV<PV<Ts>>>` in `all<...::value...>`) is substituted once per
// element of it, and one that does not substitute (`all<...>`, whose argument looks into a trait
// left invalid) is walked into, so the types within it are substituted in turn.
class SubstitutedCutUseFinder : public clang::RecursiveASTVisitor<SubstitutedCutUseFinder> {
  public:
    SubstitutedCutUseFinder(clang::Sema &sema, clang::MultiLevelTemplateArgumentList args)
        : sema(sema), args(std::move(args)) {}

    bool TraverseTypeLoc(clang::TypeLoc loc, bool qualifier = true) {
        if (loc.isNull()) return true;
        if (!sema.ArgPackSubstIndex && loc.getType()->containsUnexpandedParameterPack()) {
            llvm::SmallVector<clang::UnexpandedParameterPack, 2> packs;
            sema.collectUnexpandedParameterPacks(loc, packs);
            if (clang::UnsignedOrNone size =
                    sema.getNumArgumentsInExpansionFromUnexpanded(packs, args)) {
                for (unsigned index = 0; index < *size; ++index) {
                    clang::Sema::ArgPackSubstIndexRAII element(sema, index);
                    if (!TraverseTypeLoc(loc, qualifier)) return false;
                }
                return true;
            }
        }
        clang::Sema::SFINAETrap trap(sema);
        if (clang::TypeSourceInfo *type =
                sema.SubstType(loc, args, loc.getBeginLoc(), clang::DeclarationName()))
            return finder.TraverseTypeLoc(type->getTypeLoc());
        return RecursiveASTVisitor::TraverseTypeLoc(loc, qualifier);
    }
    bool found() const { return finder.found; }

  private:
    clang::Sema &sema;
    clang::MultiLevelTemplateArgumentList args;
    CutUseFinder finder;
};
} // namespace detail

// #380: whether [record] is cut at the depth limit, or its own declarations or attributes use a
// cut record by value (CutUseFinder). Clang reads the size of an invalid record as a placeholder
// rather than failing, so once an earlier guard cut `PV<int>`, `Sz<int>`'s
// `int a[sizeof(PV<T>)]` or `Sa<int>`'s `static_assert(sizeof(PV<T>) > 0)` instantiates
// cleanly; the wrapper's compile completes `PV<int>` afresh and fails.
inline bool needsCut(const clang::CXXRecordDecl *record) {
    return detail::CutUseFinder().needs(record);
}

// #412: whether [record]'s instantiation dropped a `static_assert` of its pattern whose condition
// names, substituted with [record]'s arguments, a type that needs a cut record (CutUseFinder).
// Clang drops one whose condition it cannot instantiate, as a lookup into a trait an earlier
// guard left invalid (`is_trivially_copyable<BoxV<PV<int>>>::value`), and keeps [record] valid.
inline bool droppedAssertNeedsCut(clang::Sema &sema, const clang::CXXRecordDecl *record) {
    const clang::CXXRecordDecl *pattern = record->getTemplateInstantiationPattern();
    auto asserts = [](const clang::CXXRecordDecl *of) {
        return llvm::count_if(of->decls(), llvm::IsaPred<clang::StaticAssertDecl>);
    };
    if (!pattern || asserts(record) == asserts(pattern)) return false;
    detail::SubstitutedCutUseFinder finder(sema, sema.getTemplateInstantiationArgs(record));
    for (const clang::Decl *decl : pattern->decls())
        if (const auto *assert = llvm::dyn_cast<clang::StaticAssertDecl>(decl))
            finder.TraverseStmt(const_cast<clang::Expr *>(assert->getAssertExpr()));
    return finder.found();
}

// The partial specializations of [spec]'s template that clang deduces [spec]'s arguments for.
inline llvm::SmallVector<clang::ClassTemplatePartialSpecializationDecl *, 4>
matchingPartials(clang::Sema &sema, const clang::ClassTemplateSpecializationDecl *spec) {
    llvm::SmallVector<clang::ClassTemplatePartialSpecializationDecl *, 4> partials;
    spec->getSpecializedTemplate()->getPartialSpecializations(partials);
    llvm::erase_if(partials, [&](auto *partial) {
        clang::sema::TemplateDeductionInfo info(spec->getPointOfInstantiation());
        return sema.DeduceTemplateArguments(partial, spec->getTemplateArgs().asArray(), info) !=
               clang::TemplateDeductionResult::Success;
    });
    return partials;
}

// (#351) Of [matches], the partial specialization clang's partial ordering picks, as
// getPatternForClassTemplateSpecialization does: the one more specialized than every other, or
// null when none is (the partials are ambiguous).
inline clang::ClassTemplatePartialSpecializationDecl *
orderedPartial(clang::Sema &sema, clang::SourceLocation at,
               llvm::ArrayRef<clang::ClassTemplatePartialSpecializationDecl *> matches) {
    clang::ClassTemplatePartialSpecializationDecl *best = matches.front();
    for (auto *partial : matches.drop_front())
        if (sema.getMoreSpecializedPartialSpecialization(partial, best, at) == partial)
            best = partial;
    for (auto *partial : matches)
        if (partial != best &&
            sema.getMoreSpecializedPartialSpecialization(partial, best, at) != best)
            return nullptr;
    return best;
}

// #341 BRIDGE: have clang instantiate [spec] when the parse never did, so partialPattern
// reports the partial specialization clang's partial ordering picks for it. A specialization
// named only through a pointer or reference (`Tm<float*> *`) is left uninstantiated, and an
// uninstantiated one still names the primary template whatever it would match. (#362) One of a
// template without partials is instantiated too, so its members can be read: they may name a
// specialization that does have them (`N<int>`'s `M<T*> held`). Only an undefined template
// without partials is left alone, having nothing to instantiate. Diagnostics are suppressed
// (Sema is asked, never required, to complete the type): a body clang cannot instantiate marks
// [spec] invalid instead of surfacing as an error in the user's header. 0 when [spec] can be
// bound; otherwise it is invalid, however it got instantiated (an earlier specialization's
// instantiation may have done it), or its own body is missing -- the instantiation left it
// incomplete (ambiguous partials, or an undefined primary no partial matches), or (#348) it is
// an explicit specialization declared but never defined. An instantiation's body is its
// pattern's, so only those two are asked. Then 2 (#371), bindable or not, when an instantiation
// that reached postParseTemplateDepth (a by-value member growing without end, or a chain deeper
// than the parse allows), its own or an earlier one's, cut it or a record its completion holds,
// or (#380) one they need complete (needsCut). (#351) Otherwise why it cannot be bound: 1 when
// its primary template is undefined and no partial matches it, 3 when clang marked it invalid,
// 4 when it is an explicit specialization declared only, 5 when partials match it ambiguously,
// 6 when the partial clang's partial ordering picks for it is declared only.
inline int instantiateSpecialization(clang::ASTUnit *unit,
                                     clang::ClassTemplateSpecializationDecl *spec) {
    if (!spec) return 0;
    clang::QualType type = spec->getASTContext().getCanonicalTagType(spec);
    bool asked = true;
    switch (spec->getSpecializationKind()) {
    case clang::TSK_Undeclared: {
        llvm::SmallVector<clang::ClassTemplatePartialSpecializationDecl *, 4> partials;
        clang::ClassTemplateDecl *primary = spec->getSpecializedTemplate();
        primary->getPartialSpecializations(partials);
        asked = !(partials.empty() && !primary->getTemplatedDecl()->hasDefinition()) && unit &&
                unit->hasSema();
        if (asked) PostParseSema(unit).sema.isCompleteType(spec->getLocation(), type);
        break;
    }
    case clang::TSK_ExplicitSpecialization:
        break;
    default:
        asked = false;
    }
    if (PostParseSema::anyCut(spec->getASTContext()) && anyInCompletion(spec, needsCut, false))
        return 2;
    int completion = asked ? bindableState(type) : 0;
    bool invalid = spec->isInvalidDecl() || completion == 2;
    if (!invalid && completion == 0) return 0;
    if (spec->isExplicitSpecialization()) return invalid ? 3 : 4;
    // Left undefined though partials match it: what clang's own partial ordering resolves it to.
    if (!spec->hasDefinition() && unit && unit->hasSema()) {
        PostParseSema guard(unit);
        auto matches = matchingPartials(guard.sema, spec);
        if (!matches.empty()) {
            auto *chosen = orderedPartial(guard.sema, spec->getPointOfInstantiation(), matches);
            if (!chosen) return 5;
            if (!chosen->hasDefinition()) return 6;
        }
    }
    return invalid ? 3 : 1;
}

// Whether [visit] holds for some record that completing [from] instantiates: [from], its bases
// and its by-value fields, transitively. A pointer or reference names a record without completing
// it. With [dependentOnly] (#366) the walk keeps to what only an instantiation's arguments name: it
// steps from an instantiated record only along a base or field its pattern spells dependently, and
// stops at any record that is no instantiation. Everything else was completed where the header
// defined it.
inline bool anyInCompletion(const clang::CXXRecordDecl *from,
                            llvm::function_ref<bool(const clang::CXXRecordDecl *)> visit,
                            bool dependentOnly = false) {
    llvm::SmallPtrSet<const clang::CXXRecordDecl *, 16> seen;
    llvm::SmallVector<const clang::CXXRecordDecl *, 16> pending{from};
    while (!pending.empty()) {
        const clang::CXXRecordDecl *record = pending.pop_back_val()->getDefinition();
        if (!record || !seen.insert(record).second) continue;
        if (visit(record)) return true;
        const clang::CXXRecordDecl *pattern =
            dependentOnly ? record->getTemplateInstantiationPattern() : nullptr;
        if (dependentOnly && !pattern) continue;
        // A class's direct bases are distinct types, so a base the pattern spells concretely is
        // the one of the same type.
        llvm::SmallPtrSet<const clang::Type *, 4> concreteBases;
        if (pattern)
            for (const clang::CXXBaseSpecifier &base : pattern->bases())
                if (!base.getType()->isDependentType())
                    concreteBases.insert(base.getType()->getCanonicalTypeUnqualified().getTypePtr());
        for (const clang::CXXBaseSpecifier &base : record->bases())
            if (const auto *next = base.getType()->getAsCXXRecordDecl();
                next && !concreteBases.contains(
                            base.getType()->getCanonicalTypeUnqualified().getTypePtr()))
                pending.push_back(next);
        // An instantiation's fields are its pattern's, in order.
        auto patternField = pattern ? pattern->field_begin() : clang::RecordDecl::field_iterator();
        for (const clang::FieldDecl *field : record->fields()) {
            bool concrete = pattern && patternField != pattern->field_end() &&
                            !(patternField++)->getType()->isDependentType();
            if (const auto *next =
                    field->getType()->getBaseElementTypeUnsafe()->getAsCXXRecordDecl();
                next && !concrete)
                pending.push_back(next);
        }
    }
    return false;
}

// #345 BRIDGE: a specialization clang cut off at its template recursion depth limit within
// [spec]'s completion, or null. A partial specialization naming its own template with growing
// arguments (`R<T*> : R<T**>`, or a `R<T**>` field) instantiates without end. With diagnostics
// suppressed (instantiateSpecialization) clang stops at the limit without marking anything: the
// partial match it can no longer deduce falls back to the primary, leaving every specialization
// of the chain complete and valid. The wrapper's compile instantiates the chain unsuppressed and
// fails on the limit. So the cut is an implicit instantiation from the primary template that a
// partial specialization matches when clang's deduction is rerun at depth 0, and that a
// specialization of the same template instantiated from a partial completes through dependent
// steps alone: the chain reached the limit only because that template's partial kept naming more
// of it (so either template of `MA<T*> : MB<T**>`, `MB<T*> : MA<T**>` qualifies). A match alone
// is no cut, since the rerun sees the end of the TU, not the point of instantiation: a partial
// declared later (`L<int*>` used by value above `L<T*>`) or an argument completed later (#359:
// `S<Inc>` used while `Inc` is incomplete fails `S<T, decltype(void(sizeof(T)))>`) leaves
// clang's choice of the primary standing, in the wrapper's compile too. Nor is a partial-built
// specialization that holds such an instance a link (#366), whether its pattern names it
// concretely or through a plain struct (`S<Holder>`, `struct Holder { S<Inc> h; }`): the header
// completed those where it defined them, at depth 0 and with diagnostics live, so a recursion
// through them would have failed the parse. Every link of a chain clang cut grows from the
// arguments of the one before it, so it is an instantiation its predecessor's pattern names
// dependently.
inline const clang::ClassTemplateSpecializationDecl *
truncatedInstantiation(clang::ASTUnit *unit, const clang::ClassTemplateSpecializationDecl *spec) {
    if (!spec || !unit || !unit->hasSema()) return nullptr;
    PostParseSema guard(unit);
    clang::Sema &sema = guard.sema;
    const clang::ClassTemplateSpecializationDecl *cut = nullptr;
    anyInCompletion(spec, [&](const clang::CXXRecordDecl *record) {
        const auto *instance = llvm::dyn_cast<clang::ClassTemplateSpecializationDecl>(record);
        if (!instance || partialPattern(instance) ||
            instance->getSpecializationKind() != clang::TSK_ImplicitInstantiation)
            return false;
        clang::ClassTemplateDecl *primary = instance->getSpecializedTemplate();
        if (matchingPartials(sema, instance).empty() ||
            llvm::none_of(primary->specializations(), [&](const auto *other) {
                return partialPattern(other) &&
                       anyInCompletion(
                           other, [&](const auto *next) { return next == record; }, true);
            }))
            return false;
        cut = instance;
        return true;
    });
    return cut;
}

// #340 BRIDGE: whether the type a forcing translation unit's `struct [forceName] { T value; }`
// forces can be bound — bindableState's answer, or 3 when the field names no declared type
// (`p::Nope<int>` for an undeclared `Nope`: clang recovered the field as an `int`), or 2 when
// the struct itself never parsed. The forcing struct's field is the one place the forced type
// is named, and the field has already made clang try to complete it; the wrapper #includes the
// same struct, so any answer but 0 is a wrapper that cannot compile.
inline int forcedTypeState(clang::ASTUnit *unit, const char *forceName) {
    for (const clang::Decl *decl : unit->getASTContext().getTranslationUnitDecl()->decls()) {
        const auto *record = llvm::dyn_cast<clang::CXXRecordDecl>(decl);
        if (!record || record->getName() != forceName || !record->isThisDeclarationADefinition() ||
            record->field_empty())
            continue;
        const clang::FieldDecl *value = *record->field_begin();
        if (value->isInvalidDecl() && !value->getType()->getAsTagDecl()) return 3;
        int state = bindableState(value->getType());
        return state == 0 && value->isInvalidDecl() ? 1 : state;
    }
    return 2;
}

// #332 BRIDGE: a partial specialization's own template parameters (the `T` of `Tm<T*>`); null
// for any other record. They live on ClassTemplatePartialSpecializationDecl, which is unbound.
inline const clang::TemplateParameterList *
partialParameters(const clang::CXXRecordDecl *pattern) {
    const auto *partial =
        llvm::dyn_cast_or_null<clang::ClassTemplatePartialSpecializationDecl>(pattern);
    return partial ? partial->getTemplateParameters() : nullptr;
}

// Phase D BRIDGE (#46): the "::"-joined qualified name INCLUDING inline namespaces.
// libclang's fullyQualified walk joins every named semantic parent — `std::string`'s
// template spells `std::__cxx11::basic_string` — but NamedDecl::getQualifiedNameAsString
// suppresses redundant inline namespaces by default (SuppressInlineNamespaceMode::
// Redundant), spelling `std::basic_string`. The mismatch breaks resolution on the cpp
// path: the basic_string ClassTemplate element's qualified name (built from the model's
// REAL namespace chain, which includes the inline __cxx11) never matches the type-use
// spelling, so std::string members silently drop. Print with None instead.
inline std::string qualifiedName(const clang::NamedDecl *decl) {
    if (!decl) return std::string();
    clang::PrintingPolicy policy(decl->getASTContext().getLangOpts());
    policy.SuppressInlineNamespace =
        llvm::to_underlying(clang::PrintingPolicy::SuppressInlineNamespaceMode::None);
    std::string out;
    llvm::raw_string_ostream os(out);
    decl->printQualifiedName(os, policy);
    return out;
}

namespace detail {
// How the generated wrapper writes a template argument (#487): whole, from the global scope, and so
// that it reads back as the same argument, which clang's own printer does not promise (it writes
// the null `int *` as `nullptr`, INT_MIN as a `long`). Names start with `::`, which no parameter of
// the wrapper hides, and a tag has its keyword, so no function hides it (`struct ::stat`).
class ArgumentSpeller {
  public:
    explicit ArgumentSpeller(clang::Sema &sema) : sema(sema), context(sema.getASTContext()) {}

    // Whether everything written so far can be: not when it names a local or unnamed type, a
    // private or protected member, or a declaration another one hides, nor for the kinds of type
    // and value not handled below.
    bool writable = true;

    std::string arguments(llvm::ArrayRef<clang::TemplateArgument> args) {
        std::string out;
        for (const clang::TemplateArgument &arg : args) {
            std::string one = arg.getKind() == clang::TemplateArgument::Pack
                                  ? arguments(arg.pack_elements())
                                  : argument(arg);
            out += (out.empty() || one.empty() ? "" : ", ") + one;
        }
        return out;
    }

  private:
    clang::Sema &sema;
    clang::ASTContext &context;

    std::string fail() {
        writable = false;
        return std::string();
    }

    // A value is cast to its type, which an `auto` parameter takes from it.
    std::string argument(const clang::TemplateArgument &arg) {
        switch (arg.getKind()) {
        case clang::TemplateArgument::Type:
            return type(arg.getAsType());
        case clang::TemplateArgument::Integral: {
            // No literal is wider.
            if (arg.getAsIntegral().getBitWidth() > 64) return fail();
            llvm::SmallString<24> value;
            arg.getAsIntegral().toString(value);
            return "(" + type(arg.getIntegralType()) + ")" + value.str().str();
        }
        case clang::TemplateArgument::NullPtr:
            return "(" + type(arg.getNullPtrType()) + ")nullptr";
        case clang::TemplateArgument::Declaration:
            return address(arg.getAsDecl(), arg.getParamTypeForDecl());
        case clang::TemplateArgument::Template:
            return name(arg.getAsTemplate().getAsTemplateDecl());
        default:
            return fail();
        }
    }

    // [decl] as an argument for a parameter of type [param], a pointer or reference to it.
    std::string address(const clang::ValueDecl *decl, clang::QualType param) {
        // `T *P = array` takes the array's first element, not its address.
        const clang::ArrayType *array = context.getAsArrayType(decl->getType());
        bool decays = array && param->isPointerType() &&
                      context.hasSameUnqualifiedType(array->getElementType(),
                                                     param->getPointeeType());
        std::string out = (param->isReferenceType() || decays ? "" : "&") + name(decl);
        // Before C++17 no cast is allowed here, but no parameter is `auto` either.
        return context.getLangOpts().CPlusPlus17 ? "(" + type(param) + ")" + out : out;
    }

    // [of], declaring [inner]: what is written around a name, but with none.
    std::string type(clang::QualType of, const std::string &inner = std::string()) {
        // Suffixes bind before `*` and `&`.
        std::string suffixed =
            !inner.empty() && (inner[0] == '*' || inner[0] == '&') ? "(" + inner + ")" : inner;
        // Not the canonical type's own, which has an element's qualifiers on the array.
        if (const clang::ArrayType *array = context.getAsArrayType(of)) {
            const auto *sized = llvm::dyn_cast<clang::ConstantArrayType>(array);
            if (!sized && !llvm::isa<clang::IncompleteArrayType>(array)) return fail();
            return type(array->getElementType(),
                        suffixed + "[" + (sized ? std::to_string(sized->getZExtSize()) : "") + "]");
        }
        of = of.getCanonicalType();
        if (of.getQualifiers().hasNonFastQualifiers()) return fail();
        std::string qualifiers = of.getQualifiers().getAsString();
        if (!qualifiers.empty()) qualifiers += " ";
        if (const auto *pointer = of->getAs<clang::PointerType>())
            return type(pointer->getPointeeType(), "*" + qualifiers + inner);
        if (const auto *reference = of->getAs<clang::ReferenceType>())
            return type(reference->getPointeeType(),
                        (of->isLValueReferenceType() ? "&" : "&&") + inner);
        if (const auto *member = of->getAs<clang::MemberPointerType>())
            return type(member->getPointeeType(),
                        "(" + name(member->getMostRecentCXXRecordDecl()) + "::*" + qualifiers +
                            inner + ")");
        if (const auto *function = of->getAs<clang::FunctionProtoType>())
            return this->function(function, suffixed);
        std::string out = qualifiers;
        if (const auto *tag = of->getAsTagDecl())
            out += (tag->getDeclName() ? tag->getKindName().str() + " " : "") + name(tag);
        else if (of->isBuiltinType())
            out += of.getUnqualifiedType().getAsString(clang::PrintingPolicy(context.getLangOpts()));
        else
            return fail();
        return inner.empty() ? out : out + " " + inner;
    }

    std::string function(const clang::FunctionProtoType *of, const std::string &inner) {
        // A calling convention or another attribute.
        if (of->getExtInfo() != clang::FunctionType::ExtInfo() || of->hasExtParameterInfos())
            return fail();
        std::string params;
        for (clang::QualType param : of->param_types())
            params += (params.empty() ? "" : ", ") + type(param);
        if (of->isVariadic()) params += params.empty() ? "..." : ", ...";
        std::string qualifiers = of->getMethodQuals().getAsString();
        if (!qualifiers.empty()) qualifiers = " " + qualifiers;
        if (of->getRefQualifier() != clang::RQ_None)
            qualifiers += of->getRefQualifier() == clang::RQ_LValue ? " &" : " &&";
        if (of->isNothrow() && context.getLangOpts().CPlusPlus17) qualifiers += " noexcept";
        return type(of->getReturnType(), inner + "(" + params + ")" + qualifiers);
    }

    // The qualified name of [decl], as part of another's when [scope].
    std::string name(const clang::NamedDecl *decl, bool scope = false) {
        if (!decl || decl->getAccess() == clang::AS_private ||
            decl->getAccess() == clang::AS_protected ||
            // Their arguments, or for the last a value, would have to be written too.
            (decl->getAsFunction() && decl->getAsFunction()->getPrimaryTemplate()) ||
            llvm::isa<clang::VarTemplateSpecializationDecl, clang::TemplateParamObjectDecl>(decl))
            return fail();
        // What the name has to find: a specialization is found through its template, and an
        // unnamed type through its typedef.
        const clang::NamedDecl *named = decl;
        const auto *spec = llvm::dyn_cast<clang::ClassTemplateSpecializationDecl>(decl);
        const auto *tag = llvm::dyn_cast<clang::TagDecl>(decl);
        if (spec) named = spec->getSpecializedTemplate();
        else if (tag && !tag->getDeclName()) named = tag->getTypedefNameForAnonDecl();
        if (!named || !named->getDeclName()) return fail();
        // An anonymous namespace is not written; its members are found from the one around it.
        const clang::DeclContext *in = decl->getDeclContext()->getRedeclContext();
        while (in->isNamespace() && llvm::cast<clang::NamespaceDecl>(in)->isAnonymousNamespace())
            in = in->getParent()->getRedeclContext();
        std::string out;
        if (!in->isTranslationUnit()) {
            const auto *around = llvm::dyn_cast<clang::NamedDecl>(in);
            if (!around || in->isFunctionOrMethod()) return fail();
            out = name(around, true);
        }
        clang::LookupResult found(sema, named->getDeclName(), named->getLocation(),
                                  scope ? clang::Sema::LookupNestedNameSpecifierName
                                  : named == tag ? clang::Sema::LookupTagName
                                                 : clang::Sema::LookupOrdinaryName);
        found.suppressDiagnostics();
        sema.LookupQualifiedName(found, const_cast<clang::DeclContext *>(in));
        if (found.isAmbiguous() || llvm::none_of(found, [&](const clang::NamedDecl *one) {
                return one->getUnderlyingDecl()->getCanonicalDecl() == named->getCanonicalDecl();
            }))
            return fail();
        out += "::" + named->getNameAsString();
        // `operator>` is not the end of the arguments, nor `operator-` with one after it `->`.
        if (named->getDeclName().getNameKind() == clang::DeclarationName::CXXOperatorName)
            out += " ";
        if (spec) out += "<" + arguments(spec->getTemplateArgs().asArray()) + ">";
        return out;
    }
};

// The type of the variable the wrapper passes for a parameter of [type], with any reference
// removed. It is spelled from what TypeBuilder decodes, which has no `volatile`, and no `const` on a
// pointer to something const at any depth (`const int *const *` is `const int **`). Null when no
// spelling names the type: arrays below a pointer, and template arguments that lose a qualifier.
inline clang::QualType passedType(const clang::ASTContext &context, clang::QualType type) {
    bool isConst = type.isConstQualified();
    if (type->isObjectPointerType()) {
        clang::QualType pointee = passedType(context, type->getPointeeType());
        if (pointee.isNull() || pointee->isArrayType()) return clang::QualType();
        type = context.getPointerType(pointee);
        for (;; pointee = pointee->getPointeeType()) {
            isConst &= !pointee.isConstQualified();
            if (!pointee->isObjectPointerType()) break;
        }
    }
    const auto *alias = type->getAs<clang::TemplateSpecializationType>();
    for (; alias && alias->isTypeAlias(); alias = type->getAs<clang::TemplateSpecializationType>())
        type = alias->getAliasedType();
    llvm::SmallVector<clang::TemplateArgument, 4> args;
    templateArgs(type, args);
    for (const clang::TemplateArgument &arg : args) {
        if (arg.getKind() != clang::TemplateArgument::Type) continue;
        clang::QualType written = arg.getAsType().getNonReferenceType();
        clang::QualType passed = passedType(context, written);
        // A const pointer is spelled as a pointer to const.
        if (passed.isNull() || !context.hasSameType(passed, written) ||
            (written->isObjectPointerType() && arg.getAsType().isConstQualified()))
            return clang::QualType();
    }
    type = type.getUnqualifiedType();
    return isConst ? type.withConst() : type;
}

// The arguments the wrapper of [function] calls it with, or false when it has no way to pass one.
inline bool wrapperArguments(clang::ASTContext &context, const clang::FunctionDecl *function,
                             llvm::SmallVectorImpl<clang::Expr *> &out) {
    for (const clang::ParmVarDecl *param : function->parameters()) {
        clang::QualType type = passedType(context, param->getType().getNonReferenceType());
        if (type.isNull()) return false;
        // The variable for a pointer is not const itself, nor is the view the wrapper makes of a
        // string. A `unique_ptr` passed by value is moved from.
        const clang::CXXRecordDecl *record = type->getAsCXXRecordDecl();
        std::string name = record ? record->getQualifiedNameAsString() : std::string();
        if (type->isObjectPointerType() || name == "llvm::StringRef")
            type = type.getUnqualifiedType();
        bool moved = param->getType()->isRValueReferenceType() ||
                     (!param->getType()->isReferenceType() && name == "std::unique_ptr");
        out.push_back(new (context) clang::OpaqueValueExpr(
            function->getLocation(), type, moved ? clang::VK_XValue : clang::VK_LValue));
    }
    return true;
}

// Whether the wrapper's expression for the constructor or binary operator [method], which has no
// place for template arguments, is known to pick it: `new S(x)` or `*thiz + x`.
inline bool expressionPicks(PostParseSema &guard, clang::CXXMethodDecl *method,
                            llvm::ArrayRef<clang::Expr *> values) {
    clang::Sema &sema = guard.sema;
    clang::SourceLocation at = method->getLocation();
    clang::EnterExpressionEvaluationContext unevaluated(
        sema, clang::Sema::ExpressionEvaluationContext::Unevaluated);
    clang::QualType type = sema.getASTContext().getCanonicalTagType(method->getParent());
    const clang::FunctionDecl *picked = nullptr;
    if (llvm::isa<clang::CXXConstructorDecl>(method)) {
        llvm::SmallVector<clang::Expr *, 4> args(values);
        clang::InitializationSequence initialization(
            sema, clang::InitializedEntity::InitializeTemporary(type),
            clang::InitializationKind::CreateDirect(at, at, at), args);
        for (const auto &step : initialization.steps())
            if (step.Kind == clang::InitializationSequence::SK_ConstructorInitialization)
                picked = step.Function.Function;
    } else {
        auto *thiz = new (sema.getASTContext()) clang::OpaqueValueExpr(at, type, clang::VK_LValue);
        clang::ExprResult result = sema.BuildBinOp(
            sema.TUScope, at,
            clang::BinaryOperator::getOverloadedOpcode(method->getOverloadedOperator()), thiz,
            values[0]);
        const auto *call = result.isUsable() ? llvm::dyn_cast<clang::CXXOperatorCallExpr>(
                                                   result.get()->IgnoreImplicit())
                                             : nullptr;
        if (call) picked = call->getDirectCallee();
    }
    // The wrapper's compiler goes deeper, where another candidate may fit differently.
    return picked && picked->getCanonicalDecl() == method->getCanonicalDecl() && !guard.mayBeCut();
}

// Whether a call naming [function] with [values], and with the template arguments [written] when
// not null, is known to pick it rather than another function or none. The wrapper calls a member
// on an object that is not const, or for a static one through its class.
inline bool callPicks(PostParseSema &guard, clang::FunctionDecl *function,
                      llvm::ArrayRef<clang::Expr *> values,
                      clang::TemplateArgumentListInfo *written) {
    clang::Sema &sema = guard.sema;
    clang::SourceLocation at = function->getLocation();
    auto *method = llvm::dyn_cast<clang::CXXMethodDecl>(function);
    clang::QualType object;
    if (method && !method->isStatic())
        object = sema.getASTContext().getCanonicalTagType(method->getParent());
    auto lvalue = clang::Expr::Classification::makeSimpleLValue();
    clang::LookupResult found(sema, function->getNameInfo(), clang::Sema::LookupOrdinaryName);
    found.suppressDiagnostics();
    clang::DeclContext *in = function->getDeclContext();
    sema.LookupQualifiedName(found, method ? in : in->getEnclosingNamespaceContext());
    clang::OverloadCandidateSet candidates(at, clang::OverloadCandidateSet::CSK_Normal);
    for (auto it = found.begin(); it != found.end(); ++it) {
        clang::NamedDecl *decl = (*it)->getUnderlyingDecl();
        auto *primary = llvm::dyn_cast<clang::FunctionTemplateDecl>(decl);
        auto *plain = llvm::dyn_cast<clang::FunctionDecl>(decl);
        if (primary && !object.isNull())
            sema.AddMethodTemplateCandidate(
                primary, it.getPair(), llvm::cast<clang::CXXRecordDecl>((*it)->getDeclContext()),
                written, object, lvalue, values, candidates);
        else if (primary)
            sema.AddTemplateOverloadCandidate(primary, it.getPair(), written, values, candidates);
        else if (plain && !written && !object.isNull())
            sema.AddMethodCandidate(it.getPair(), object, lvalue, values, candidates);
        else if (plain && !written)
            sema.AddOverloadCandidate(plain, it.getPair(), values, candidates);
    }
    clang::OverloadCandidateSet::iterator best;
    bool picked = candidates.BestViableFunction(sema, at, best) == clang::OR_Success &&
                  best->Function->getCanonicalDecl() == function->getCanonicalDecl();
    // The wrapper's compiler goes deeper, where another candidate may fit differently.
    return picked && (candidates.size() == 1 || !guard.mayBeCut());
}

// The fewest of [values] that a call of [function] can pass, leaving the others to their defaults,
// and still pick it (callPicks), as every longer call does; one more than all when none does.
inline size_t fewestArguments(PostParseSema &guard, clang::FunctionDecl *function,
                              llvm::ArrayRef<clang::Expr *> values,
                              clang::TemplateArgumentListInfo *written, bool unnamed) {
    size_t count = values.size() + 1;
    auto picks = [&](llvm::ArrayRef<clang::Expr *> passed) {
        return unnamed
                   ? expressionPicks(guard, llvm::cast<clang::CXXMethodDecl>(function), passed)
                   : callPicks(guard, function, passed, written);
    };
    while (count > function->getMinRequiredArguments() && picks(values.take_front(count - 1)))
        --count;
    return count;
}
} // namespace detail

// #487 BRIDGE: how the generated wrapper calls the function template specialization [function]: the
// fewest arguments it may pass, then the template arguments it writes after the name
// (`1<int, struct ::p::S>`), if any. The name alone may also call another function that fits
// better, or none if an argument cannot be deduced; but where it does call it with as few,
// writing the arguments could only break that, as clang then instantiates every template of the
// name with them. When the wrapper cannot call it with them either, why (no such reason starts
// with a digit). Empty when [function] is no specialization. Sema is asked which function a call
// picks, so ask only after the walk. [unnamed] (#497) says the wrapper calls the member [function]
// by an expression that does not name it (expressionPicks), so has no place for the arguments.
inline std::string specializationArgs(clang::ASTUnit *unit, clang::FunctionDecl *function,
                                      bool unnamed) {
    if (function->getDependentSpecializationInfo())
        return "clang has not instantiated it with its class template's arguments, so how to call "
               "it is not known";
    const clang::TemplateArgumentList *args = function->getTemplateSpecializationArgs();
    if (!args || !unit || !unit->hasSema()) return std::string();
    const auto *method = llvm::dyn_cast<clang::CXXMethodDecl>(function);
    if (method && method->getRefQualifier() == clang::RQ_RValue)
        return "it is `&&`-qualified, and the wrapper calls it on an lvalue";
    if (method && method->isExplicitObjectMemberFunction())
        return "it declares its object as a parameter, which the wrapper passes as an argument";
    PostParseSema guard(unit);
    clang::Sema &sema = guard.sema;
    llvm::SmallVector<clang::Expr *, 4> values;
    if (!detail::wrapperArguments(sema.getASTContext(), function, values))
        return "the wrapper has no way to pass one of its arguments (such as an array of arrays, or "
               "a template specialization with a `volatile` argument)";
    size_t bare = detail::fewestArguments(guard, function, values, nullptr, unnamed);
    if (bare == function->getMinRequiredArguments()) return std::to_string(bare);
    std::string unknown =
        "whether a call can pick it is not known: a template needed to tell may recurse deeper "
        "than " + std::to_string(postParseTemplateDepth());
    if (unnamed) {
        if (bare <= values.size()) return std::to_string(bare);
        return guard.mayBeCut() ? unknown
                                : "the wrapper's call of it picks another function or none, and has "
                                  "no place to write its template arguments";
    }
    // An explicit pack takes every argument after it; those can only be deduced.
    llvm::ArrayRef<clang::TemplateArgument> writing = args->asArray().take_until(
        [](const auto &arg) { return arg.getKind() == clang::TemplateArgument::Pack; });
    writing = args->asArray().take_front(writing.size() + 1);
    detail::ArgumentSpeller speller(sema);
    std::string out = "<" + speller.arguments(writing) + ">";
    if (!speller.writable)
        return bare <= values.size()
                   ? std::to_string(bare)
                   : "its name alone does not call it, and the wrapper has no way to write one of "
                     "its template arguments (such as a local, unnamed or private type)";
    clang::TemplateArgumentListInfo written(function->getLocation(), function->getLocation());
    for (const clang::TemplateArgument &arg : writing)
        for (const clang::TemplateArgument &one :
             arg.getKind() == clang::TemplateArgument::Pack ? arg.pack_elements()
                                                            : llvm::ArrayRef(arg)) {
            clang::TemplateArgumentLoc loc = sema.getTrivialTemplateArgumentLoc(
                one, clang::QualType(), function->getLocation());
            // To `decltype(auto)` (C++17) a name is a value, but the cast the wrapper writes is not.
            if (sema.getLangOpts().CPlusPlus17 &&
                one.getKind() == clang::TemplateArgument::Declaration &&
                one.getParamTypeForDecl()->isReferenceType()) {
                clang::Expr *name = loc.getSourceExpression();
                auto *value = new (sema.getASTContext())
                    clang::ParenExpr(name->getBeginLoc(), name->getEndLoc(), name);
                loc = clang::TemplateArgumentLoc(clang::TemplateArgument(value, false), value);
            }
            written.addArgument(loc);
        }
    size_t fewest = detail::fewestArguments(guard, function, values, &written, unnamed);
    if (std::min(bare, fewest) <= values.size())
        return bare <= fewest ? std::to_string(bare) : std::to_string(fewest) + out;
    if (guard.mayBeCut()) return unknown;
    return "no call can pick it: with its template arguments, " + out + ", one fits another "
           "template of its name as well or better, or cannot deduce the rest";
}

// #507 BRIDGE: whether the wrapper cannot write `new T()` for [record]: no default constructor of
// it is usable and public. Clang is asked, which declares the implicit one, so ask only after the
// walk. False for a template's pattern: only each of its specializations can tell.
inline bool lacksDefaultConstructor(clang::ASTUnit *unit, clang::CXXRecordDecl *record) {
    record = record->getDefinition();
    if (!record || record->isDependentContext() || !unit || !unit->hasSema()) return false;
    const auto *constructor = PostParseSema(unit).sema.LookupDefaultConstructor(record);
    return !constructor || constructor->isDeleted() || constructor->getAccess() != clang::AS_public;
}

// The specialization's TEMPLATE name, qualified — the decl-side equivalent of
// createForType(forTemplateBase=true)'s referencedDecl.fullyQualified (libclang's
// clang_getTypeDeclaration resolves a TST to its ClassTemplateDecl and a resolved
// specialization to its ClassTemplateSpecializationDecl; both spell the "::"-joined
// semantic-parent chain — inline namespaces included, hence qualifiedName above).
inline std::string templateBaseName(const clang::QualType &type) {
    if (type.isNull()) return std::string();
    if (const auto *spec = type->getAs<clang::TemplateSpecializationType>())
        if (const auto *decl = spec->getTemplateName().getAsTemplateDecl())
            return qualifiedName(decl);
    if (const auto *record = type->getAsCXXRecordDecl())
        return qualifiedName(record);
    return std::string();
}

// Phase D BRIDGE (#46): a template type parameter's default TYPE argument
// (`typename _Alloc = std::allocator<_Tp>`). hasDefaultArgument() itself IS bound;
// getDefaultArgument() returns a TemplateArgumentLoc (clang 19+), which isn't a bindable
// surface yet — this helper unwraps it to the QualType the model decode consumes. A null
// QualType signals "no default / not a type default" (mirroring templateArgAsType's
// convention above).
inline clang::QualType defaultArgType(const clang::TemplateTypeParmDecl *parm) {
    if (!parm || !parm->hasDefaultArgument()) return clang::QualType();
    const clang::TemplateArgument &arg = parm->getDefaultArgument().getArgument();
    if (arg.getKind() != clang::TemplateArgument::Type) return clang::QualType();
    return arg.getAsType();
}

inline std::string defaultArgText(clang::ParmVarDecl *parm) {
    if (!parm || !parm->hasDefaultArg()) {
        return std::string();
    }
    // getDefaultArgRange (not getDefaultArg()->getSourceRange()): it self-guards the
    // unparsed/uninstantiated default states getDefaultArg() asserts on.
    const clang::ASTContext &ctx = parm->getASTContext();
    return clang::Lexer::getSourceText(
               clang::CharSourceRange::getTokenRange(parm->getDefaultArgRange()),
               ctx.getSourceManager(), ctx.getLangOpts())
        .str();
}

// #252/#257 BRIDGE: did clang error-recover [decl] without marking it invalid?
//
// A record or enum: does it own a parse error (detail::ownsParseError, #257)? A field or
// variable: does it own one too (a rejected bit-field width, #263)? Then, for anything but a
// tag: does its written type reach an error-recovered declaration anywhere inside it? For a
// function that is its return and parameter types, for a field or variable its type, for a
// typedef / alias its underlying type — each walked through the typedefs it names and every
// type node they contain (detail::InvalidDeclFinder). Clang marks only the declaration it
// could not read invalid, substituting `int` for the unknown type, so a function whose
// parameter is `Cb` (`typedef void (*Cb)(H2)`, `typedef Handle H2`) is valid to clang yet
// would bind as `(Int) -> Unit`. Other kinds (namespaces) answer false: those are judged by
// their own isInvalidDecl(). The walk needs RecursiveASTVisitor, TypeLoc and the collected
// diagnostics, none a bindable surface, hence one bound bool.
inline bool reachesRecoveredDecl(const clang::Decl *decl) {
    if (!decl) return false;
    if (const auto *tag = llvm::dyn_cast<clang::TagDecl>(decl))
        return detail::isErrorRecovered(tag);
    auto *mutableDecl = const_cast<clang::Decl *>(decl);
    clang::TypeSourceInfo *info = nullptr;
    clang::QualType type;
    if (auto *declarator = llvm::dyn_cast<clang::DeclaratorDecl>(mutableDecl)) {
        info = declarator->getTypeSourceInfo();
        type = declarator->getType();
    } else if (auto *alias = llvm::dyn_cast<clang::TypedefNameDecl>(mutableDecl)) {
        info = alias->getTypeSourceInfo();
        type = alias->getUnderlyingType();
    } else {
        return false;
    }
    if (llvm::isa<clang::FieldDecl, clang::VarDecl>(decl) && detail::ownsParseError(decl))
        return true;
    detail::InvalidDeclFinder finder;
    if (info) {
        finder.TraverseTypeLoc(info->getTypeLoc());
    } else {
        finder.TraverseType(type);
    }
    return finder.found;
}

namespace detail {
inline std::string spellLocation(const clang::Decl *owner, clang::SourceLocation at) {
    clang::PresumedLoc loc = owner->getASTContext().getSourceManager().getPresumedLoc(at);
    if (loc.isInvalid() || !loc.getFilename()) return std::string();
    return std::string(loc.getFilename()) + ":" + std::to_string(loc.getLine()) + ":" +
           std::to_string(loc.getColumn());
}
} // namespace detail

// #185 BRIDGE: the presumed `file:line:col` of a declaration, as one string.
//
// SourceLocation / PresumedLoc are value types with no bindable surface here (and binding
// SourceManager wholesale would drag in most of Basic/), so the whole lookup is done C++-side
// and the position comes back already spelled. An empty string means "no usable location"
// (an invalid loc, or a decl synthesized by the compiler) and the caller leaves the element
// unlocated. This is what lets a dropped binding be reported against real C++ source instead
// of a bare symbol name.
inline std::string declLocation(const clang::Decl *decl) {
    if (!decl) return std::string();
    return detail::spellLocation(decl, decl->getLocation());
}

// #288: the same spelling for a base specifier of [record], at the base's written type (not
// the `public`/`virtual` keyword that may begin it). A CXXBaseSpecifier is not a Decl and has
// no ASTContext of its own, so the owning record supplies the SourceManager.
inline std::string baseLocation(const clang::Decl *record, const clang::CXXBaseSpecifier *base) {
    if (!record || !base) return std::string();
    return detail::spellLocation(record, base->getBaseTypeLoc());
}
} // namespace kppbridge

#endif // KPLUSPLUS_KRAPPER_PARSE_CLANG_SLICE_H_
