package dev.amautomix.diagnostics;

import java.util.*;

/** Reconstructs a small genre forest from the ordered catalog genre IDs and
 * their observed attributes.parentId edges.
 *
 * The original consumes a forest of Genre{id, subgenres}; this adapter only
 * accepts the shape the catalog response actually provides. A unique root is
 * required, every parent edge must point inside the observed set, and the
 * first non-root genre in response order is treated as the main genre. The
 * main rule is logged explicitly; it is a working reconstruction, not a proof
 * that a7510 uses the same rule.
 *
 * a7510 was dumped and inspected: it builds diagnostic strings and validates
 * the forest, but has no indexed load across its whole body (retab at
 * 0x2721a82ac), so it never picks an element from an array. The genre rule
 * c41a4 instead receives the main genre through registers x0/x1 and iterates
 * only the subgenre array supplied in x3. The original therefore carries an
 * explicit main genre upstream; Android's catalog adapter has to infer it. */
final class TahoeGenreHierarchy {
    record Tree(String rootId, String mainId, Set<String> ancestorIds,
                Set<String> descendantIds, Set<String> significantIds) {
        Tree {
            ancestorIds = Set.copyOf(ancestorIds);
            descendantIds = Set.copyOf(descendantIds);
            significantIds = Set.copyOf(significantIds);
        }
    }
    record Result(Tree tree, String reason, List<String> roots) {
        static Result unresolved(String reason, Collection<String> roots) {
            return new Result(null, reason, List.copyOf(roots));
        }
    }

    static Result build(List<String> orderedIds, Map<String, String> parentById) {
        if (orderedIds == null || orderedIds.isEmpty())
            return Result.unresolved("no-genre-ids", List.of());
        var ids = new LinkedHashSet<String>();
        for (String id : orderedIds) if (id != null && !id.isEmpty()) ids.add(id);
        if (ids.isEmpty()) return Result.unresolved("no-genre-ids", List.of());
        for (var entry : parentById.entrySet()) {
            if (!ids.contains(entry.getKey()))
                return Result.unresolved("parent-for-unobserved-child", List.of(entry.getKey()));
            if (!ids.contains(entry.getValue()))
                return Result.unresolved("missing-parent-node", List.of(entry.getValue()));
        }
        var children = new LinkedHashMap<String, List<String>>();
        for (String id : ids) children.put(id, new ArrayList<>());
        var roots = new ArrayList<String>();
        for (String id : ids) {
            String parent = parentById.get(id);
            if (parent == null) roots.add(id);
            else children.get(parent).add(id);
        }
        if (hasCycle(ids, parentById)) return Result.unresolved("genre-cycle", List.of());
        if (roots.size() != 1)
            return Result.unresolved(roots.isEmpty() ? "no-root-genre" : "multiple-root-genres", roots);
        String root = roots.get(0);
        String main = null;
        for (String id : ids) if (!id.equals(root)) { main = id; break; }
        if (main == null) main = root;
        var ancestors = new LinkedHashSet<String>();
        for (String parent = parentById.get(main); parent != null; parent = parentById.get(parent)) {
            ancestors.add(parent);
            if (parent.equals(root)) break;
        }
        if (!main.equals(root) && !ancestors.contains(root))
            return Result.unresolved("main-not-under-root", roots);
        var descendants = new LinkedHashSet<String>();
        collectDescendants(main, children, descendants);
        descendants.remove(main);
        var significant = new LinkedHashSet<String>();
        for (String id : ids) if (!id.equals(root)) significant.add(id);
        if (significant.isEmpty()) significant.add(root);
        return new Result(new Tree(root, main, ancestors, descendants, significant), "resolved", roots);
    }

    private static boolean hasCycle(Set<String> ids, Map<String, String> parentById) {
        for (String id : ids) {
            var seen = new HashSet<String>();
            for (String node = id; node != null; node = parentById.get(node))
                if (!seen.add(node)) return true;
        }
        return false;
    }

    private static void collectDescendants(String id, Map<String, List<String>> children,
                                           Set<String> output) {
        if (!output.add(id)) return;
        for (String child : children.getOrDefault(id, List.of()))
            collectDescendants(child, children, output);
    }

    private TahoeGenreHierarchy() {}
}
