package com.zdan.paimengaicodemother.task;

import com.google.javascript.jscomp.Compiler;
import com.google.javascript.jscomp.NodeTraversal;
import com.google.javascript.jscomp.Scope;
import com.google.javascript.jscomp.SourceFile;
import com.google.javascript.jscomp.parsing.Config;
import com.google.javascript.jscomp.parsing.ParserRunner;
import com.google.javascript.rhino.ErrorReporter;
import com.google.javascript.rhino.Node;
import com.helger.css.decl.CSSDeclaration;
import com.helger.css.decl.CSSExpression;
import com.helger.css.decl.CSSExpressionMemberFunction;
import com.helger.css.decl.CSSExpressionMemberTermURI;
import com.helger.css.decl.visit.CSSVisitor;
import com.helger.css.decl.visit.DefaultCSSVisitor;
import com.helger.css.reader.CSSReader;
import com.helger.css.reader.CSSReaderDeclarationList;
import com.helger.css.reader.CSSReaderSettings;
import com.helger.css.reader.errorhandler.DoNothingCSSInterpretErrorHandler;
import com.helger.css.reader.errorhandler.DoNothingCSSParseErrorHandler;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Entities;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** 从实际交付目录提取可证明被页面引用的图片链接。 */
public final class PublishedImageManifest {
    private static final Set<String> IMAGE_PROPERTIES = Set.of(
            "background", "background-image", "border-image", "border-image-source", "content", "cursor",
            "list-style", "list-style-image", "mask", "mask-image", "mask-border", "mask-border-source",
            "-webkit-mask", "-webkit-mask-image", "shape-outside");
    private static final Set<String> IMAGE_FUNCTIONS = Set.of(
            "image", "image-set", "-webkit-image-set", "cross-fade", "-webkit-cross-fade");
    private static final Config SCRIPT_CONFIG = ParserRunner.createConfig(Config.LanguageMode.ES_NEXT,
            Config.JsDocParsing.TYPES_ONLY, Config.RunMode.STOP_AFTER_ERROR, Set.of(), false, Config.StrictMode.SLOPPY);

    private final Set<String> candidates;
    private final Predicate<String> matches;
    private final Set<String> referenced = new LinkedHashSet<>();

    private PublishedImageManifest(Set<String> candidates, Predicate<String> matches) {
        this.candidates = candidates;
        this.matches = matches;
    }

    public static Set<String> referencedUrls(Path root, Set<String> reservedUrls) throws IOException {
        return reservedUrls.isEmpty() ? Set.of()
                : new PublishedImageManifest(reservedUrls, reservedUrls::contains).collect(root);
    }

    public static Set<String> referencedUrls(Path root, Predicate<String> matches) throws IOException {
        return new PublishedImageManifest(null, matches).collect(root);
    }

    private Set<String> collect(Path root) throws IOException {
        Set<Path> scripts = new LinkedHashSet<>();
        try (var paths = Files.walk(root)) {
            var files = paths.iterator();
            while (files.hasNext() && !complete()) {
                Path file = files.next();
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                if (name.endsWith(".html") || name.endsWith(".htm")) {
                    html(Files.readString(file));
                } else if (name.endsWith(".css")) {
                    stylesheet(Files.readString(file));
                } else if (name.endsWith(".js") || name.endsWith(".mjs")) {
                    scripts.add(file.toAbsolutePath().normalize());
                }
            }
        }
        if (!complete()) {
            scripts(scripts);
        }
        return Set.copyOf(referenced);
    }

    private boolean complete() {
        return candidates != null && referenced.containsAll(candidates);
    }

    private void exactUrl(String url) {
        if (matches.test(url)) {
            referenced.add(url);
        }
    }

    private void srcset(String srcset) {
        int cursor = 0;
        while (cursor < srcset.length()) {
            while (cursor < srcset.length() && (Character.isWhitespace(srcset.charAt(cursor)) || srcset.charAt(cursor) == ',')) {
                cursor++;
            }
            int start = cursor;
            while (cursor < srcset.length() && !Character.isWhitespace(srcset.charAt(cursor))) {
                cursor++;
            }
            String url = srcset.substring(start, cursor);
            String trimmed = url.replaceFirst(",+$", "");
            exactUrl(trimmed);
            if (trimmed.length() == url.length()) {
                while (cursor < srcset.length() && srcset.charAt(cursor) != ',') {
                    cursor++;
                }
            }
        }
    }

    private void html(String markup) {
        var document = Jsoup.parse(markup);
        document.select("template, noscript").remove();
        document.select("img[src]").forEach(image -> exactUrl(image.attr("src").strip()));
        document.select("img[srcset], picture source[srcset]").forEach(image -> srcset(image.attr("srcset")));
        document.select("style").forEach(style -> stylesheet(style.data()));
        document.select("[style]").forEach(element -> {
            var declarations = CSSReaderDeclarationList.readFromString(element.attr("style"), cssSettings());
            if (declarations != null) {
                declarations.getAllDeclarations().forEach(this::declaration);
            }
        });
    }

    private static CSSReaderSettings cssSettings() {
        return new CSSReaderSettings()
                .setCustomErrorHandler(new DoNothingCSSParseErrorHandler())
                .setCustomExceptionHandler(exception -> {})
                .setInterpretErrorHandler(new DoNothingCSSInterpretErrorHandler());
    }

    private void stylesheet(String css) {
        var sheet = CSSReader.readFromStringReader(css, cssSettings());
        if (sheet != null) {
            CSSVisitor.visitCSS(sheet, new DefaultCSSVisitor() {
                @Override
                public void onDeclaration(CSSDeclaration declaration) {
                    PublishedImageManifest.this.declaration(declaration);
                }
            });
        }
    }

    private void declaration(CSSDeclaration declaration) {
        if (IMAGE_PROPERTIES.contains(declaration.getProperty().toLowerCase(Locale.ROOT))) {
            imageValues(declaration.getExpression());
        }
    }

    private void imageValues(CSSExpression expression) {
        for (var member : expression.getAllMembers()) {
            if (member instanceof CSSExpressionMemberTermURI url) {
                exactUrl(url.getURIString());
            } else if (member instanceof CSSExpressionMemberFunction function
                    && IMAGE_FUNCTIONS.contains(function.getFunctionName().toLowerCase(Locale.ROOT))) {
                imageValues(function.getExpression());
            }
        }
    }

    private void scripts(Set<Path> files) throws IOException {
        var modules = new LinkedHashMap<Path, ScriptModule>();
        var modulesWithReferences = new ArrayList<ScriptModule>();
        var dependencies = new ArrayDeque<Path>();
        // 只有已知完整链接时才能用字面量预筛；未知平台链接也必须进入解析。
        Set<String> literals = new HashSet<>();
        if (candidates != null) {
            literals.addAll(candidates);
            candidates.forEach(url -> literals.add(Entities.escape(url)));
        }
        for (Path file : files) {
            String source = Files.readString(file);
            if (candidates == null || literals.stream().anyMatch(source::contains)) {
                ScriptModule module = loadScript(file, source, modules, dependencies);
                if (module != null) {
                    modulesWithReferences.add(module);
                }
            }
        }
        // 运行时和共享分块可能只导出工厂，本身没有任何待发布的 URL。
        while (!dependencies.isEmpty()) {
            Path dependency = dependencies.removeFirst();
            if (files.contains(dependency) && !modules.containsKey(dependency)) {
                loadScript(dependency, Files.readString(dependency), modules, dependencies);
            }
        }
        boolean changed;
        do {
            changed = false;
            for (ScriptModule module : modules.values()) {
                if (module != null) {
                    changed |= module.resolveFactories(modules);
                }
            }
        } while (changed);
        for (ScriptModule module : modulesWithReferences) {
            module.calls.forEach((call, binding) -> {
                VueFactory factory = module.factories.get(binding.declaration());
                if (factory == VueFactory.STATIC_HTML) {
                    Node markup = call.getSecondChild();
                    if (markup != null && markup.isStringLit()) {
                        html(markup.getString());
                    }
                } else if (factory == VueFactory.VNODE) {
                    collectVueImage(call, binding.scope());
                }
            });
        }
    }

    private static ScriptModule loadScript(Path file, String source, Map<Path, ScriptModule> modules,
                                           ArrayDeque<Path> dependencies) {
        Node script = ParserRunner.parse(SourceFile.fromCode(file.toString(), source), source, SCRIPT_CONFIG,
                new ErrorReporter() {
                    @Override
                    public void warning(String message, String file, int line, int column) {}

                    @Override
                    public void error(String message, String file, int line, int column) {}
                }).ast;
        ScriptModule module = script == null ? null : new ScriptModule(file, script);
        modules.put(file, module);
        if (module != null) {
            module.imports.values().forEach(binding -> dependencies.add(binding.file()));
            module.reexports.values().forEach(binding -> dependencies.add(binding.file()));
        }
        return module;
    }

    private enum VueFactory { VNODE, STATIC_HTML }

    private record ModuleExport(Path file, String name) {}

    private record ScopedCall(Node declaration, Scope scope) {}

    private static final class ScriptModule {
        private final Map<String, Node> declarations = new LinkedHashMap<>();
        private final Map<Node, ModuleExport> imports = new LinkedHashMap<>();
        private final Map<String, String> exports = new LinkedHashMap<>();
        private final Map<String, ModuleExport> reexports = new LinkedHashMap<>();
        private final Map<Node, ScopedCall> calls = new LinkedHashMap<>();
        private final Map<Node, VueFactory> factories = new LinkedHashMap<>();
        private final List<Node> wrappers = new ArrayList<>();

        private ScriptModule(Path file, Node script) {
            Set<String> staticSymbols = new LinkedHashSet<>();
            List<Node> functions = new ArrayList<>();
            Node body = script.hasOneChild() && script.getFirstChild().isModuleBody()
                    ? script.getFirstChild() : script;
            for (Node statement : body.children()) {
                Node declaration = statement;
                if (statement.isImport()) {
                    readImport(file, statement);
                } else if (statement.isExport()) {
                    declaration = readExport(file, statement);
                }
                if (declaration.isFunction()) {
                    Node name = declaration.getFirstChild();
                    declarations.put(name.getString(), name);
                    functions.add(declaration);
                } else if (declaration.isConst()) {
                    for (Node name : declaration.children()) {
                        if (name.isName() && isStaticSymbol(name.getFirstChild())) {
                            staticSymbols.add(name.getString());
                        }
                    }
                }
            }
            for (Node function : functions) {
                Node name = function.getFirstChild();
                if (isVueFactory(function)) {
                    factories.put(name, VueFactory.VNODE);
                } else if (isStaticFactory(function, staticSymbols)) {
                    factories.put(name, VueFactory.STATIC_HTML);
                } else {
                    wrappers.add(function);
                }
            }
            if (declarations.isEmpty()) {
                return;
            }
            NodeTraversal.traverse(new Compiler(), script, new NodeTraversal.AbstractPostOrderCallback() {
                @Override
                public void visit(NodeTraversal traversal, Node node, Node parent) {
                    if (!node.isCall() || !node.getFirstChild().isName()) {
                        return;
                    }
                    String name = node.getFirstChild().getString();
                    Node declaration = declarations.get(name);
                    Scope scope = traversal.getScope();
                    var variable = declaration == null ? null : scope.getVar(name);
                    if (variable != null && variable.getNode() == declaration) {
                        calls.put(node, new ScopedCall(declaration, scope));
                    }
                }
            });
        }

        private void readImport(Path file, Node statement) {
            Path from = localModule(file, statement.getLastChild());
            if (from == null) {
                return;
            }
            Node defaultName = statement.getFirstChild();
            if (defaultName.isName()) {
                importBinding(defaultName, new ModuleExport(from, "default"));
            }
            Node specs = statement.getSecondChild();
            if (specs.isImportSpecs()) {
                for (Node spec : specs.children()) {
                    importBinding(spec.getLastChild(), new ModuleExport(from, spec.getFirstChild().getString()));
                }
            }
        }

        private void importBinding(Node name, ModuleExport binding) {
            declarations.put(name.getString(), name);
            imports.put(name, binding);
        }

        private Node readExport(Path file, Node statement) {
            Node declaration = statement.getFirstChild();
            boolean isDefault = statement.getBooleanProp(Node.EXPORT_DEFAULT);
            if (declaration.isExportSpecs()) {
                Path from = localModule(file, statement.getLastChild());
                for (Node spec : declaration.children()) {
                    String name = spec.getFirstChild().getString();
                    String as = spec.getLastChild().getString();
                    if (from != null) {
                        reexports.put(as, new ModuleExport(from, name));
                    } else if (statement.hasOneChild()) {
                        exports.put(as, name);
                    }
                }
            } else if (declaration.isFunction()) {
                String name = declaration.getFirstChild().getString();
                exports.put(isDefault ? "default" : name, name);
            } else if (isDefault && declaration.isName()) {
                exports.put("default", declaration.getString());
            }
            return declaration;
        }

        private boolean resolveFactories(Map<Path, ScriptModule> modules) {
            boolean changed = false;
            for (var entry : imports.entrySet()) {
                if (!factories.containsKey(entry.getKey())) {
                    VueFactory imported = exportedFactory(entry.getValue(), modules);
                    if (imported != null) {
                        factories.put(entry.getKey(), imported);
                        changed = true;
                    }
                }
            }
            for (Node function : wrappers) {
                Node name = function.getFirstChild();
                if (!factories.containsKey(name) && forwardsToVueFactory(function, calls, factories)) {
                    factories.put(name, VueFactory.VNODE);
                    changed = true;
                }
            }
            return changed;
        }
    }

    private static Path localModule(Path file, Node specifier) {
        if (!specifier.isStringLit()) {
            return null;
        }
        String name = specifier.getString();
        if (!name.startsWith("./") && !name.startsWith("../")) {
            return null;
        }
        try {
            return file.resolveSibling(name).normalize();
        } catch (InvalidPathException ignored) {
            return null;
        }
    }

    private static VueFactory exportedFactory(ModuleExport binding, Map<Path, ScriptModule> modules) {
        Set<ModuleExport> visited = new HashSet<>();
        while (binding != null && visited.add(binding)) {
            ScriptModule module = modules.get(binding.file());
            if (module == null) {
                return null;
            }
            String name = module.exports.get(binding.name());
            if (name != null) {
                return module.factories.get(module.declarations.get(name));
            }
            binding = module.reexports.get(binding.name());
        }
        return null;
    }

    private static List<Node> descendants(Node root) {
        var pending = new ArrayDeque<Node>();
        var found = new ArrayList<Node>();
        pending.push(root);
        while (!pending.isEmpty()) {
            Node next = pending.pop();
            found.add(next);
            next.children().forEach(pending::push);
        }
        return found;
    }

    private static boolean isVueFactory(Node function) {
        Node params = function.getSecondChild();
        if (params.getChildCount() < 2) {
            return false;
        }
        return descendants(function.getLastChild()).stream().filter(Node::isObjectLit).anyMatch(object ->
                sameName(property(object, "type"), paramName(params.getFirstChild()))
                && sameName(property(object, "props"), paramName(params.getSecondChild()))
                && property(object, "shapeFlag") != null && property(object, "patchFlag") != null
                && property(object, "__v_" + "isVNode") != null);
    }

    private static boolean forwardsToVueFactory(Node function, Map<Node, ScopedCall> calls,
                                                 Map<Node, VueFactory> factories) {
        Node params = function.getSecondChild();
        if (params.getChildCount() < 2 || !function.getLastChild().hasOneChild()
                || !function.getLastChild().getFirstChild().isReturn()) {
            return false;
        }
        Node call = function.getLastChild().getFirstChild().getFirstChild();
        if (call == null || !call.isCall()) {
            return false;
        }
        if (call.hasTwoChildren()) {
            // Vue 的块工厂把节点工厂的结果交给单参数的块初始化函数。
            call = call.getSecondChild();
        }
        ScopedCall binding = calls.get(call);
        return binding != null && factories.get(binding.declaration()) == VueFactory.VNODE
                && call.getChildCount() >= 3
                && sameName(call.getSecondChild(), paramName(params.getFirstChild()))
                && sameName(call.getChildAtIndex(2), paramName(params.getSecondChild()));
    }

    private static boolean isStaticSymbol(Node symbol) {
        return symbol != null && symbol.isCall() && symbol.getChildCount() == 2
                && symbol.getFirstChild().matchesQualifiedName("Symbol.for")
                && symbol.getSecondChild().isStringLit()
                && symbol.getSecondChild().getString().equals("v-stc");
    }

    private static boolean isStaticFactory(Node function, Set<String> staticSymbols) {
        Node params = function.getSecondChild();
        Node body = function.getLastChild();
        if (params.getChildCount() != 2 || body.getChildCount() != 2 || !body.getFirstChild().isConst()
                || !body.getFirstChild().hasOneChild() || !body.getLastChild().isReturn()) {
            return false;
        }
        Node variable = body.getFirstChild().getFirstChild();
        Node call = variable.getFirstChild();
        Node returned = body.getLastChild().getFirstChild();
        if (!variable.isName() || call == null || !call.isCall() || call.getChildCount() != 4
                || returned == null || !returned.isComma() || !sameName(returned.getLastChild(), variable)) {
            return false;
        }
        Node type = call.getSecondChild();
        Node assignment = returned.getFirstChild();
        if (!type.isName() || !staticSymbols.contains(type.getString()) || !call.getChildAtIndex(2).isNull()
                || !sameName(call.getLastChild(), paramName(params.getFirstChild())) || !assignment.isAssign()) {
            return false;
        }
        Node count = assignment.getFirstChild();
        return count.isGetProp() && count.getString().equals("staticCount") && sameName(count.getFirstChild(), variable)
                && sameName(assignment.getLastChild(), paramName(params.getSecondChild()));
    }

    private static Node paramName(Node param) {
        return param.isDefaultValue() ? param.getFirstChild() : param;
    }

    private static boolean sameName(Node left, Node right) {
        return left != null && left.isName() && right.isName() && left.getString().equals(right.getString());
    }

    private static Node property(Node object, String key) {
        for (Node child : object.children()) {
            if (child.isStringKey() && child.getString().equals(key)) {
                return child.getFirstChild();
            }
        }
        return null;
    }

    private static Node constant(Node value, Scope scope) {
        if (value == null || !value.isName()) {
            return value;
        }
        var variable = scope.getVar(value.getString());
        if (variable == null || variable.getNode() == null || !variable.getNode().getParent().isConst()) {
            return null;
        }
        return variable.getInitialValue();
    }

    private void collectVueImage(Node call, Scope scope) {
        if (call.getChildCount() < 3 || !call.getSecondChild().isStringLit()) {
            return;
        }
        String tag = call.getSecondChild().getString();
        Node props = constant(call.getChildAtIndex(2), scope);
        if (props == null || !props.isObjectLit() || !(tag.equals("img") || tag.equals("source"))) {
            return;
        }
        // 提升后的对象只使用字面量属性，避免在调用处错误解析对象定义里的局部标识符。
        boolean inlineProps = call.getChildAtIndex(2) == props;
        Node src = property(props, "src");
        if (inlineProps) {
            src = constant(src, scope);
        }
        if (tag.equals("img") && src != null && src.isStringLit()) {
            exactUrl(src.getString());
        }
        Node srcset = property(props, "srcset");
        if (inlineProps) {
            srcset = constant(srcset, scope);
        }
        if (srcset != null && srcset.isStringLit()) {
            srcset(srcset.getString());
        }
    }
}
