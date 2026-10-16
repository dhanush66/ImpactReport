package io.spmp.impact.extract.resolver;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;

import io.spmp.impact.extract.BodyCollector;
import io.spmp.impact.extract.BoundaryResolver;
import io.spmp.impact.extract.ExtractionBatch;
import io.spmp.impact.extract.GlobalIndex;
import io.spmp.impact.model.GraphEdges.OverridesEdge;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Models Java virtual dispatch: a call written against a supertype actually runs the
 * most-derived override at runtime, and the static call graph cannot see that.
 *
 * <pre>
 *   CommitListener (interface)
 *     └ WorkFlowCommitListener      abstract, extends BulkMgmtListener
 *         └ WorkFlowBulkCommitListener        declares completeADActions()      :159
 *             │   class ReqMonitorFollowCommitAction extends Thread             :262
 *             │       run() { ... completeADActions(); ... }                    :367
 *             └ CommitGroupAttributes          overrides completeADActions()    :824
 * </pre>
 *
 * The call at line 367 statically binds to {@code WorkFlowBulkCommitListener.completeADActions},
 * so patching {@code CommitGroupAttributes.completeADActions} looks unreachable from the
 * request that starts that thread. This resolver adds the edge the runtime would take.
 *
 * <h2>Why this runs in afterAll</h2>
 * Dispatch needs the whole hierarchy — ancestors, and every concrete descendant. Neither is
 * known while Pass 1 is still populating the index, so Pass 1 only <em>collects</em>
 * (declared methods and self-call sites) and all resolution happens in {@link #afterAll}
 * against the frozen {@link GlobalIndex}, the same shape {@code ReflectionResolver} uses.
 *
 * <h2>What counts as a dispatch site</h2>
 * Only calls on {@code this}:
 * <ul>
 *   <li>{@code m()} — unqualified, receiver is the enclosing instance.</li>
 *   <li>{@code this.m()} and {@code Outer.this.m()} — explicit.</li>
 *   <li><b>{@code super.m()} is excluded.</b> It is statically bound by the JLS; emitting a
 *       dispatch edge there would point at the override that super deliberately bypasses —
 *       the exact inverse of what runs.</li>
 *   <li>{@code other.m()} on some other variable is excluded; interface-typed receivers are
 *       {@code InterfaceResolver}'s job and would be double-counted here.</li>
 * </ul>
 *
 * <p>The receiver is resolved against the <b>enclosing-class chain</b>, innermost first: the
 * declaring class, then each class lexically around it. An unqualified call in an inner class
 * may target an outer instance, which is exactly the shape of the example — the call at line
 * 367 sits in {@code ReqMonitorFollowCommitAction extends Thread}, but the method belongs to
 * the enclosing {@code WorkFlowBulkCommitListener}. Resolving against the declaring class
 * alone dropped that site entirely.
 *
 * <h2>Where the data comes from</h2>
 * Nothing is re-derived from the AST that the pipeline already has:
 * <ul>
 *   <li><b>Call sites</b> — the {@link BodyCollector.CallSite} list handed to
 *       {@link #visitMethod}, the same sites Pass 2 turns into CALLS edges. Its
 *       {@code kind} already separates {@code m()}, {@code this.m()} and {@code super.m()}.</li>
 *   <li><b>Hierarchy</b> — {@link GlobalIndex#transitiveAncestors} upward to find what a call
 *       binds to, {@link GlobalIndex#transitiveDescendants} downward to find what can run
 *       instead, and {@link GlobalIndex#classOf} to step out through enclosing classes.</li>
 *   <li><b>Declarations</b> — {@link GlobalIndex#methodsOn}, with parameter types recovered
 *       from the method FQN that {@code CoreExtractor} writes as {@code owner.name(A,B)}.</li>
 * </ul>
 * Only {@code final} classes and private/final/abstract methods are collected here, because
 * neither the index nor the call sites record them.
 *
 * <h2>What is not virtual</h2>
 * {@code static}, {@code private} and {@code final} methods, and members of {@code final}
 * classes, bind statically. A {@code private} method sharing a signature with a subclass
 * method is not an override at all.
 *
 * <h2>One target per (site, concrete class)</h2>
 * For a given runtime type, exactly one implementation runs: the most-derived one at or
 * above it. {@code completeADActions()} exists on both {@code WorkFlowBulkCommitListener}
 * and {@code CommitGroupAttributes}; a {@code CommitGroupAttributes} instance runs only the
 * latter, while a sibling subclass that does not override it runs the former. Emitting an
 * edge to every class that declares the signature would assert calls that never happen.
 *
 * <h2>Edge emitted</h2>
 * An {@code OVERRIDES} edge <b>from the method containing the call to the implementation that
 * runs</b>. Note the direction: this is not the classical "B.m overrides A.m" relation, and
 * the two endpoints generally do not share a signature. This resolver is the only writer of
 * {@code :OVERRIDES} — the index-driven pass that once emitted the classical pairs has been
 * removed, so nothing emits them and no query should assume they exist.
 *
 * <p>Consumed by {@code SliceExecutor.expandWithDispatchers}, which traverses the edge
 * <em>backwards</em>: given a changed implementation it collects the methods that dispatch to
 * it, then the ordinary backward slices find the entry points reaching those. Reversing that
 * traversal would expand a changed method into things it dispatches to — not callers of it —
 * and silently widen every report.
 *
 * <h2>Known limitations</h2>
 * <ul>
 *   <li>Call sites inside <b>constructors</b> are not seen: {@code BoundaryResolver} has no
 *       constructor hook ({@code CoreExtractor.walkConstructorForPass1} does not invoke
 *       resolvers). Virtual calls during construction are therefore missed.</li>
 *   <li>Call sites match declarations on {@link BodyCollector.CallSite#argTypes}, which holds
 *       the parameter types of the declaration {@code MethodCallExpr.resolve()} chose — so when
 *       the call resolved, matching is exact, subtyping and varargs included. When it did not,
 *       every entry is {@link BodyCollector#UNKNOWN_ARG}, matching degrades to arity, and
 *       same-arity overloads are each dispatched rather than one picked arbitrarily.</li>
 *   <li>Generic erasure is approximated textually ({@code List<Foo>} → {@code List}), so a
 *       generic base method and a specialised subclass method are not recognised as an
 *       override pair.</li>
 * </ul>
 */
public class DynamicBindingResolver implements BoundaryResolver {

    /**
     * Cap on dispatch edges from a single call site. An interface with many implementors
     * multiplies by every method, and past some fan-out the edges stop carrying information —
     * the same reasoning behind {@code ReflectionResolver.MAX_TABLE_CANDIDATES}.
     */
    private static final int MAX_TARGETS_PER_SITE = 64;

    /**
     * A declaration read back out of {@link GlobalIndex}. Parameter types are recovered from
     * {@link GlobalIndex.MethodSig#fqn()}, which {@code CoreExtractor} builds as
     * {@code owner.name(paramTypes)} — so the index already carries the full signature and
     * this resolver no longer keeps a second copy of every method in the repo.
     */
    private record DeclaredMethod(String fqn, String ownerFqn, String simpleName,
                                  List<String> paramTypes, boolean virtual) {}

    /**
     * The dispatch sites: references to the {@link BodyCollector.CallSite} objects Pass 1
     * already built, filtered to calls through {@code this}. Not copied into a record of our
     * own — the only reason to hold them at all is that {@code CoreExtractor.runPass2} clears
     * {@code pendingCalls} to free heap before {@link #afterAll} runs.
     */
    private final ConcurrentLinkedQueue<BodyCollector.CallSite> selfCalls = new ConcurrentLinkedQueue<>();

    /**
     * Method FQNs that can never be a dispatch target: {@code private} and {@code final}
     * bind statically, {@code abstract} has no body to run. {@link GlobalIndex.MethodSig}
     * carries {@code isStatic} but none of these three, so this is the only declaration
     * state still collected in Pass 1 — a set of strings, not a second copy of every method.
     */
    private final Set<String> nonDispatchable = ConcurrentHashMap.newKeySet();
    /** Final classes cannot be subclassed, so their methods never dispatch elsewhere. */
    private final Set<String> finalClasses = ConcurrentHashMap.newKeySet();

    private volatile GlobalIndex index;

    @Override
    public void indexFrozen(GlobalIndex frozen) {
        this.index = frozen;
    }

    /**
     * Records class shape. {@link GlobalIndex.ClassInfo} carries interface/abstract but not
     * final, and exposes no way to enumerate classes, so both are collected here.
     */
    @Override
    public void visit(CompilationUnit cu, Path filePath, ExtractionBatch batch) {
        for (ClassOrInterfaceDeclaration decl : cu.findAll(ClassOrInterfaceDeclaration.class)) {
            String fqn = decl.getFullyQualifiedName().orElse(null);
            if (fqn == null) continue;              // local/anonymous: no stable FQN to key on
            // interface/abstract come from GlobalIndex.ClassInfo; only `final` is missing there.
            if (decl.isFinal()) finalClasses.add(fqn);
        }
    }

    @Override
    public void visitMethod(MethodDeclaration md, String methodFqn, String ownerFqn,
                            List<BodyCollector.CallSite> calls, ExtractionBatch local) {
        if (md.isPrivate() || md.isFinal() || md.isAbstract() || md.isStatic()) nonDispatchable.add(methodFqn);

        // BodyCollector has already classified every call's receiver, so only the two
        // through-`this` kinds are dispatch sites. EXPLICIT_SUPER is left out on purpose: the
        // JLS binds super.m() statically to the parent implementation.
        for (BodyCollector.CallSite call : calls) {
            if (call.kind() == BodyCollector.ScopeKind.ENCLOSING_THIS
                || call.kind() == BodyCollector.ScopeKind.EXPLICIT_THIS) {
                selfCalls.add(call);
            }
        }
    }

    /**
     * Where the receiver search starts: {@code resolvedScopeFqn} for {@code this.m()} /
     * {@code Outer.this.m()}, which {@code BodyCollector} already resolves to the exact class;
     * otherwise the enclosing class.
     */
    private static String receiverOf(BodyCollector.CallSite call) {
        return call.kind() == BodyCollector.ScopeKind.EXPLICIT_THIS && call.resolvedScopeFqn() != null
            ? call.resolvedScopeFqn() : call.enclosingClassFqn();
    }

    /**
     * Receivers to try for a call, innermost first: {@code fqn} and, when walking outward,
     * each lexically enclosing class. Derived from the FQN against the index rather than the
     * AST — nested types are dot-separated ({@code td.getFullyQualifiedName()}), so trimming
     * one segment at a time steps out a level, and the walk stops at the first prefix that is
     * not a class (the package).
     */
    private List<String> receiverChain(String fqn, boolean walkOutward) {
        if (fqn == null) return List.of();
        if (!walkOutward) return List.of(fqn);
        List<String> chain = new ArrayList<>(2);
        chain.add(fqn);
        String current = fqn;
        int dot;
        while ((dot = current.lastIndexOf('.')) > 0) {
            current = current.substring(0, dot);
            if (index.classOf(current) == null) break;
            chain.add(current);
        }
        return chain;
    }

    @Override
    public void afterAll(ExtractionBatch batch) {
        if (index == null) {
            System.err.println("[DynamicBindingResolver] index was never handed over; "
                + selfCalls.size() + " dispatch site(s) dropped.");
            return;
        }

        long started = System.nanoTime();
        Set<String> emitted = new HashSet<>();
        int sitesResolved = 0, capped = 0, chainHits = 0, leafSkips = 0, descendantOnly = 0;
        for (BodyCollector.CallSite site : selfCalls) {
            // Walk the receiver chain innermost-first and take the first class in which the
            // name is visible. That is the dispatch base, and the reason an unqualified call
            // inside an inner class resolves against the enclosing instance. Only a bare m()
            // walks outward — an explicit `this` names its receiver.
            boolean walkOutward = site.kind() == BodyCollector.ScopeKind.ENCLOSING_THIS;
            List<String> chain = receiverChain(receiverOf(site), walkOutward);
            String base = null;
            List<DeclaredMethod> staticTargets = List.of();
            for (String candidate : chain) {
                staticTargets = visibleMethods(candidate, site.simpleName(), site.argTypes());
                if (!staticTargets.isEmpty()) { base = candidate; break; }
            }
            if (base == null) {
                // No declaration on the receiver or anything above it in the index. That does not
                // mean nothing runs: the declaration is usually in a library superclass or
                // interface — jar classes carry no methods in the index — while the project's
                // subclasses implement it. So search downward instead: the first receiver in the
                // chain whose descendants implement the call becomes the dispatch base.
                for (String candidate : chain) {
                    List<DeclaredMethod> impls =
                        descendantImplementations(candidate, site.simpleName(), site.argTypes());
                    if (impls.isEmpty()) continue;
                    int emittedHere = 0;
                    boolean any = false;
                    for (DeclaredMethod impl : impls) {
                        if (emittedHere >= MAX_TARGETS_PER_SITE) { capped++; break; }
                        if (emitted.add(site.fromMethodFqn() + "#" + impl.fqn())) {
                            batch.overrides.add(new OverridesEdge(site.fromMethodFqn(), impl.fqn()));
                            emittedHere++;
                            any = true;
                        }
                    }
                    if (any) { sitesResolved++; descendantOnly++; }
                    break;
                }
                continue;
            }
            if (!base.equals(chain.get(0))) chainHits++;

            // A base with no descendants cannot dispatch anywhere new: every runtime type is the
            // base itself, which runs the statically bound method — already a CALLS edge from
            // Pass 2. Most sites in the repo are like this, so bail before any hierarchy work.
            if (index.transitiveDescendants(base).isEmpty()) { leafSkips++; continue; }

            int emittedHere = 0;
            boolean any = false;
            // Normally one target. Several only when argument types could not separate
            // same-arity overloads (an argument resolved to UNKNOWN_ARG); each is then
            // dispatched rather than one picked arbitrarily — for impact analysis an extra edge
            // is far cheaper than a missed caller.
            outer:
            for (DeclaredMethod staticTarget : staticTargets) {
                if (!staticTarget.virtual()) continue;      // static/private/final/abstract
                if (finalClasses.contains(staticTarget.ownerFqn())) continue;
                for (DeclaredMethod impl : implementationsFor(base, staticTarget)) {
                    if (emittedHere >= MAX_TARGETS_PER_SITE) { capped++; break outer; }
                    if (emitted.add(site.fromMethodFqn() + "#" + impl.fqn())) {
                        batch.overrides.add(new OverridesEdge(site.fromMethodFqn(), impl.fqn()));
                        emittedHere++;
                        any = true;
                    }
                }
            }
            if (any) sitesResolved++;
        }

        System.out.printf("[DynamicBindingResolver] dispatch sites=%d resolved=%d edges=%d "
                + "viaOuterInstance=%d viaDescendantsOnly=%d leafSkips=%d distinctTargets=%d in %dms%s%n",
            selfCalls.size(), sitesResolved, emitted.size(), chainHits, descendantOnly, leafSkips,
            implementationCache.size(), (System.nanoTime() - started) / 1_000_000L,
            capped > 0 ? "  (capped " + capped + " site(s) at " + MAX_TARGETS_PER_SITE + ")" : "");
    }

    // ── Memoization ──────────────────────────────────────────────────────
    //
    // afterAll used to recompute everything per call site: for each of ~28k sites it walked
    // every concrete descendant of the base and, for each, breadth-first up the hierarchy,
    // re-reading the index and re-parsing method FQNs at every step. On the ADMP repo that was
    // 72 minutes for 2,898 edges. None of that work depends on the site — only on the class
    // and method involved — so it is cached at each of the three levels it repeats.
    //
    // afterAll runs once, on one thread, after the index is frozen, so plain HashMaps suffice.

    /** (base, static target) → override implementations that can run instead of it. */
    private final Map<String, List<DeclaredMethod>> implementationCache = new HashMap<>();
    /** (receiver, name, param types) → implementations found by searching downward only. */
    private final Map<String, List<DeclaredMethod>> descendantImplCache = new HashMap<>();

    /**
     * Implementations of a call whose declaration is NOT visible on {@code receiver} or anything
     * above it in the index — typically because it is declared on a library superclass or
     * interface, and jar classes carry no methods in the index.
     *
     * <p>Matches declarations in the receiver's descendants by name and parameter types (exact
     * first, arity as fallback — the same two sweeps as {@link #visibleMethods}). Then, for each
     * concrete runtime type at or below {@code receiver}, keeps only the nearest matching
     * declaration walking up from it: that is the one that runs for an instance of that type.
     * A subclass that inherits the method from a closer ancestor therefore contributes that
     * ancestor's implementation, not a deeper one it cannot reach.
     *
     * <p>Only dispatchable declarations count: static, private, final and abstract ones are
     * never a runtime target.
     */
    private List<DeclaredMethod> descendantImplementations(String receiver, String simpleName,
                                                           List<String> paramTypes) {
        String key = receiver + "|" + simpleName + "|" + paramTypes;
        List<DeclaredMethod> cached = descendantImplCache.get(key);
        if (cached != null) return cached;

        Set<String> descendants = index.transitiveDescendants(receiver);
        List<DeclaredMethod> result = List.of();
        if (!descendants.isEmpty()) {
            Map<String, DeclaredMethod> byOwner = matchingIn(descendants, simpleName, paramTypes, true);
            if (byOwner.isEmpty()) byOwner = matchingIn(descendants, simpleName, paramTypes, false);
            if (!byOwner.isEmpty()) {
                Set<String> runtimeTypes = new LinkedHashSet<>();
                if (isConcrete(receiver)) runtimeTypes.add(receiver);
                runtimeTypes.addAll(descendants);

                LinkedHashSet<String> seen = new LinkedHashSet<>();
                List<DeclaredMethod> impls = new ArrayList<>(2);
                for (String runtimeType : runtimeTypes) {
                    if (!isConcrete(runtimeType)) continue;
                    DeclaredMethod nearest = nearestAmong(runtimeType, byOwner, receiver);
                    if (nearest != null && seen.add(nearest.fqn())) impls.add(nearest);
                }
                result = List.copyOf(impls);
            }
        }
        descendantImplCache.put(key, result);
        return result;
    }

    /** First dispatchable declaration of the call per owning class among {@code classes}. */
    private Map<String, DeclaredMethod> matchingIn(Set<String> classes, String simpleName,
                                                   List<String> paramTypes, boolean matchTypes) {
        Map<String, DeclaredMethod> byOwner = new HashMap<>();
        for (String cls : classes) {
            for (DeclaredMethod m : declarationsOn(cls, simpleName)) {
                if (!m.virtual()) continue;
                if (m.paramTypes().size() != paramTypes.size()) continue;
                if (matchTypes && !typesAccept(m.paramTypes(), paramTypes)) continue;
                byOwner.putIfAbsent(cls, m);
            }
        }
        return byOwner;
    }

    /**
     * The declaration in {@code byOwner} nearest to {@code runtimeType}, walking up breadth-first
     * through direct parents and stopping at {@code ceiling} — the matches all live below it, so
     * nothing above can be one.
     */
    private DeclaredMethod nearestAmong(String runtimeType, Map<String, DeclaredMethod> byOwner,
                                        String ceiling) {
        Deque<String> queue = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        queue.add(runtimeType);
        seen.add(runtimeType);
        while (!queue.isEmpty()) {
            String cls = queue.poll();
            DeclaredMethod hit = byOwner.get(cls);
            if (hit != null) return hit;
            if (cls.equals(ceiling)) continue;
            for (String parent : index.directParents(cls)) {
                if (seen.add(parent)) queue.add(parent);
            }
        }
        return null;
    }
    /** (runtime type, static target) → the implementation that runs; {@link #NONE} if none. */
    private final Map<String, DeclaredMethod> mostDerivedCache = new HashMap<>();
    /** owner#name → declarations, so each FQN is parsed once rather than once per lookup. */
    private final Map<String, List<DeclaredMethod>> declarationCache = new HashMap<>();
    /** Null stand-in for mostDerivedCache, since HashMap cannot tell "cached null" from absent. */
    private static final DeclaredMethod NONE = new DeclaredMethod("", "", "", List.of(), false);

    /**
     * Distinct implementations other than {@code staticTarget} itself that a call bound to it
     * with receiver {@code base} can land on at runtime: one per concrete runtime type at or
     * below {@code base}, deduplicated. The statically bound target is excluded because it is
     * already a plain CALLS edge from Pass 2; only overrides add information.
     */
    private List<DeclaredMethod> implementationsFor(String base, DeclaredMethod staticTarget) {
        String key = base + "|" + staticTarget.fqn();
        List<DeclaredMethod> cached = implementationCache.get(key);
        if (cached != null) return cached;

        Set<String> runtimeTypes = new LinkedHashSet<>();
        if (isConcrete(base)) runtimeTypes.add(base);
        runtimeTypes.addAll(index.transitiveDescendants(base));

        LinkedHashSet<String> seenImpls = new LinkedHashSet<>();
        List<DeclaredMethod> impls = new ArrayList<>(2);
        for (String runtimeType : runtimeTypes) {
            if (!isConcrete(runtimeType)) continue;
            DeclaredMethod impl = mostDerivedImplementation(runtimeType, staticTarget);
            if (impl == null || impl.fqn().equals(staticTarget.fqn())) continue;
            if (seenImpls.add(impl.fqn())) impls.add(impl);
        }
        List<DeclaredMethod> result = List.copyOf(impls);
        implementationCache.put(key, result);
        return result;
    }

    /** Instantiable classes are the only ones that contribute a runtime type. */
    private boolean isConcrete(String fqn) {
        GlobalIndex.ClassInfo info = index.classOf(fqn);
        return info != null && !info.isInterface() && !info.isAbstract();
    }

    /** Declarations of {@code simpleName} on exactly this class, read back from the index. */
    private List<DeclaredMethod> declarationsOn(String ownerFqn, String simpleName) {
        String key = ownerFqn + "#" + simpleName;
        List<DeclaredMethod> cached = declarationCache.get(key);
        if (cached != null) return cached;
        List<GlobalIndex.MethodSig> sigs = index.methodsOn(ownerFqn, simpleName);
        List<DeclaredMethod> result;
        if (sigs.isEmpty()) {
            result = List.of();
        } else {
            List<DeclaredMethod> out = new ArrayList<>(sigs.size());
            for (GlobalIndex.MethodSig sig : sigs) {
                if (sig.isConstructor()) continue;
                boolean virtual = !sig.isStatic() && !nonDispatchable.contains(sig.fqn());
                out.add(new DeclaredMethod(sig.fqn(), sig.ownerFqn(), sig.simpleName(),
                    paramTypesOfFqn(sig.fqn()), virtual));
            }
            result = List.copyOf(out);
        }
        declarationCache.put(key, result);
        return result;
    }

    /**
     * Parameter types carried inside a method FQN. {@code CoreExtractor} writes them as
     * {@code owner.name(A,B)} (see {@code CoreExtractor#walkMethod}), so the signature the
     * index already holds is enough — no second pass over declarations is needed.
     */
    private static List<String> paramTypesOfFqn(String fqn) {
        int open = fqn.indexOf('(');
        int close = fqn.lastIndexOf(')');
        if (open < 0 || close <= open) return List.of();
        String inner = fqn.substring(open + 1, close).trim();
        if (inner.isEmpty()) return List.of();

        // Split only on top-level commas. The types come from ResolvedType.describe()
        // (CoreExtractor#buildImportResolvedParamTypes), which writes a generic parameter as
        // java.util.Map<java.lang.String, java.lang.Object> — a naive split(",") turned that one
        // parameter into two, so every method taking a generic type failed the arity check and
        // could never be a dispatch target.
        List<String> types = new ArrayList<>(2);
        int depth = 0, start = 0;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (c == '<') depth++;
            else if (c == '>') depth--;
            else if (c == ',' && depth == 0) {
                types.add(normaliseType(inner.substring(start, i)));
                start = i + 1;
            }
        }
        types.add(normaliseType(inner.substring(start)));
        return types;
    }

    // ── Hierarchy resolution ─────────────────────────────────────────────

    /**
     * Declarations a call can bind to: those on {@code owner} if it has any, otherwise those
     * on its ancestors.
     *
     * <p>Two sweeps. The first requires the argument types from {@link BodyCollector.CallSite}
     * to line up with the declared parameter types, which is what separates
     * {@code setValue(String)} from {@code setValue(int)}. The second falls back to arity,
     * because the comparison is by name and cannot see subtyping — a {@code String} argument
     * passed to an {@code (Object)} parameter is a real call the strict sweep rejects.
     */
    private List<DeclaredMethod> visibleMethods(String owner, String simpleName, List<String> argTypes) {
        List<DeclaredMethod> typed = lookUp(owner, simpleName, argTypes, true);
        return !typed.isEmpty() ? typed : lookUp(owner, simpleName, argTypes, false);
    }

    private List<DeclaredMethod> lookUp(String owner, String simpleName, List<String> argTypes,
                                        boolean matchTypes) {
        List<DeclaredMethod> here = declaredOn(owner, simpleName, argTypes, matchTypes);
        if (!here.isEmpty()) return here;
        List<DeclaredMethod> inherited = new ArrayList<>(1);
        for (String ancestor : index.transitiveAncestors(owner)) {
            inherited.addAll(declaredOn(ancestor, simpleName, argTypes, matchTypes));
        }
        return inherited;
    }

    private List<DeclaredMethod> declaredOn(String owner, String simpleName, List<String> argTypes,
                                            boolean matchTypes) {
        List<DeclaredMethod> out = new ArrayList<>(1);
        for (DeclaredMethod m : declarationsOn(owner, simpleName)) {
            if (m.paramTypes().size() != argTypes.size()) continue;
            if (matchTypes && !typesAccept(m.paramTypes(), argTypes)) continue;
            out.add(m);
        }
        return out;
    }

    /**
     * Whether declared parameter types accept these argument types. Both sides go through
     * {@link #normaliseType}, since CallSite carries FQNs and the index FQN may not.
     *
     * <p>An unknown on EITHER side matches anything — guessing "no" would drop real calls.
     * On the argument side that is {@link BodyCollector#UNKNOWN_ARG}; on the declared side it
     * is the {@code "?"} {@code CoreExtractor} writes when a parameter type will not resolve.
     */
    private static boolean typesAccept(List<String> declared, List<String> actual) {
        for (int i = 0; i < declared.size(); i++) {
            String arg = actual.get(i);
            String param = declared.get(i);
            if (BodyCollector.UNKNOWN_ARG.equals(arg) || BodyCollector.UNKNOWN_ARG.equals(param)) continue;
            if (!param.equals(normaliseType(arg))) return false;
        }
        return true;
    }

    /**
     * The implementation that actually runs for an instance of {@code runtimeType}: the first
     * class declaring a true override of {@code target}, walking up from the runtime type.
     *
     * <p>Breadth-first over direct parents, so nearer declarations win. {@code transitiveAncestors}
     * returns an unordered set and cannot answer "nearest", which is the whole question here.
     */
    private DeclaredMethod mostDerivedImplementation(String runtimeType, DeclaredMethod target) {
        // Shared across bases: a call in WorkFlowCommitListener and one in
        // WorkFlowBulkCommitListener to the same target ask the same question of the same
        // concrete subclasses.
        String key = runtimeType + "|" + target.fqn();
        DeclaredMethod cached = mostDerivedCache.get(key);
        if (cached != null) return cached == NONE ? null : cached;
        DeclaredMethod found = walkUpForImplementation(runtimeType, target);
        mostDerivedCache.put(key, found == null ? NONE : found);
        return found;
    }

    private DeclaredMethod walkUpForImplementation(String runtimeType, DeclaredMethod target) {
        Deque<String> queue = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        queue.add(runtimeType);
        seen.add(runtimeType);
        while (!queue.isEmpty()) {
            String cls = queue.poll();
            for (DeclaredMethod m : declarationsOn(cls, target.simpleName())) {
                if (overrides(m, target)) return m;
            }
            if (cls.equals(target.ownerFqn())) return target;   // reached the declaration itself
            for (String parent : index.directParents(cls)) {
                if (seen.add(parent)) queue.add(parent);
            }
        }
        return null;
    }

    /**
     * True when {@code candidate} overrides {@code target}. Stricter than call-site matching:
     * parameter <em>types</em> must agree, so {@code setValue(String)} is not treated as an
     * override of {@code setValue(int)}.
     */
    private static boolean overrides(DeclaredMethod candidate, DeclaredMethod target) {
        return candidate.virtual()
            && candidate.simpleName().equals(target.simpleName())
            && candidate.paramTypes().equals(target.paramTypes());
    }

    // ── Signatures ───────────────────────────────────────────────────────

    /**
     * Textual erasure: drop type arguments and package qualifiers so the same type written
     * two ways still compares equal. {@code java.util.List<Foo>} and {@code List} both become
     * {@code List}; array depth is preserved because it is part of the signature.
     */
    private static String normaliseType(String type) {
        String t = type.trim();
        // Varargs: describe() reports String... as String[], but CoreExtractor's fallback
        // (rawParamTypes, used when md.resolve() fails) writes the source text "String...".
        // Both must normalise the same way or the same method gets two signatures.
        if (t.endsWith("...")) t = t.substring(0, t.length() - 3).trim() + "[]";
        int lt = t.indexOf('<');
        if (lt > 0) {
            int close = t.lastIndexOf('>');
            t = close > lt ? t.substring(0, lt) + t.substring(close + 1) : t.substring(0, lt);
        }
        StringBuilder arrays = new StringBuilder();
        while (t.endsWith("[]")) {
            arrays.append("[]");
            t = t.substring(0, t.length() - 2).trim();
        }
        int dot = t.lastIndexOf('.');
        if (dot >= 0) t = t.substring(dot + 1);
        return t + arrays;
    }
}
