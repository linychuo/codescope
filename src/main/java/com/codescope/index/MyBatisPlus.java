package com.codescope.index;

import com.codescope.model.MethodKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.eclipse.jdt.core.dom.IMethodBinding;
import org.eclipse.jdt.core.dom.ITypeBinding;

/**
 * Models the MyBatis-Plus framework delegation (issue #9 follow-up, found in
 * the real-project review): a project
 * {@code XxxServiceImpl extends ServiceImpl<XxxMapper, XxxEntity>} inherits
 * {@code IService}'s CRUD methods, whose library implementations delegate to
 * the mapper. Without this, a callee chain stops at the library
 * {@code IService} method and never reaches the project's mapper / SQL.
 *
 * <p>Records synthetic call edges {@code IService#method -> XxxMapper#mapperMethod}
 * for the standard CRUD names, so {@code trace_callees} crosses the framework
 * boundary. Only the method <em>names</em> are framework-fixed; the keys are
 * computed from the resolved bindings, so the signatures stay exact.
 *
 * <p>{@code ServiceImpl} need not be the direct superclass: a project base
 * class ({@code XxxServiceImpl extends BaseServiceImpl<MyMapper, E>},
 * {@code BaseServiceImpl<M, E> extends ServiceImpl<M, E>}) is common, so the
 * chain is walked and the mapper argument is read from the ancestor binding
 * resolved in the leaf type's context.
 */
final class MyBatisPlus {

    static final String SERVICE_IMPL =
            "com.baomidou.mybatisplus.extension.service.impl.ServiceImpl";
    static final String I_SERVICE =
            "com.baomidou.mybatisplus.extension.service.IService";

    /**
     * The standard {@code IService} CRUD methods and their {@code BaseMapper}
     * counterparts. Names only — the signatures come from the bindings.
     */
    private static final Map<String, String> DELEGATION = Map.ofEntries(
            Map.entry("getById", "selectById"),
            Map.entry("getOne", "selectOne"),
            Map.entry("list", "selectList"),
            Map.entry("page", "selectPage"),
            Map.entry("count", "selectCount"),
            Map.entry("exists", "exists"),
            Map.entry("save", "insert"),
            Map.entry("saveBatch", "insert"),
            Map.entry("updateById", "updateById"),
            Map.entry("update", "update"),
            Map.entry("removeById", "deleteById"),
            Map.entry("removeByIds", "deleteBatchIds"),
            Map.entry("remove", "delete"));

    private MyBatisPlus() {}

    /**
     * Records the delegation edges for a project type that extends
     * {@code ServiceImpl<Mapper, Entity>} (issue #9 follow-up). No-op for
     * every other type.
     */
    static void recordDelegations(ProjectIndex index, MethodHierarchyExtractor hierarchy,
                                   ITypeBinding typeBinding) {
        if (typeBinding == null) return;
        // Walk the superclass chain rather than testing only the direct
        // superclass: projects routinely insert their own base class
        // (BaseServiceImpl<M,T> extends ServiceImpl<M,T>) and let the
        // concrete impl extend that, so the framework supertype is often a
        // grandparent. JDT resolves the type arguments in the context of the
        // leaf type, so the mapper argument read here is the project mapper.
        ITypeBinding serviceImpl = findSuperclass(typeBinding, SERVICE_IMPL);
        if (serviceImpl == null) return;
        ITypeBinding[] typeArgs = serviceImpl.getTypeArguments();
        if (typeArgs.length < 1) return;
        ITypeBinding mapper = typeArgs[0].getErasure();
        String mapperFqn = MethodHierarchyExtractor.fqnFromBinding(mapper);
        if (mapperFqn == null || mapperFqn.isEmpty()) return;
        ITypeBinding iService = findInterface(serviceImpl, I_SERVICE);
        if (iService == null) return;
        // The project service interface this impl implements (e.g.
        // CustomerService). The delegation is scoped to that receiver type so
        // a call through one service does not surface another service's
        // mapper (issue #9 follow-up: the previous global edge leaked
        // sibling services' callers into trace_callers).
        ITypeBinding serviceInterface = findProjectInterface(typeBinding);
        if (serviceInterface == null) return;
        String serviceFqn = MethodHierarchyExtractor.fqnFromBinding(serviceInterface.getErasure());
        if (serviceFqn == null || serviceFqn.isEmpty()) return;
        for (IMethodBinding method : iService.getDeclaredMethods()) {
            String mapperName = DELEGATION.get(method.getName());
            if (mapperName == null) continue;
            MethodKey from = hierarchy.methodKeyOf(method);
            MethodKey to = findMapperMethod(mapper, mapperFqn, mapperName,
                    method.getParameterTypes().length);
            if (from != null && to != null) {
                index.recordDelegation(from, serviceFqn, to);
            }
        }
    }

    /**
     * The project service interface a {@code XxxServiceImpl} implements
     * (the super-interface that is neither {@code IService} nor a library
     * type), or null if there is none. Walks inherited interfaces too: a
     * project base class commonly declares {@code BaseServiceImpl<M,E>
     * implements XxxService} and the concrete impl only extends it, so the
     * service interface is not on the leaf's direct interface list.
     */
    private static ITypeBinding findProjectInterface(ITypeBinding typeBinding) {
        return findProjectInterface(typeBinding, new java.util.HashSet<>());
    }

    private static ITypeBinding findProjectInterface(ITypeBinding typeBinding,
                                                     java.util.Set<String> visited) {
        if (typeBinding == null) return null;
        String self = typeBinding.getErasure().getQualifiedName();
        if (self != null && !visited.add(self)) return null;
        for (ITypeBinding iface : typeBinding.getInterfaces()) {
            String fqn = iface.getErasure().getQualifiedName();
            if (I_SERVICE.equals(fqn)) continue;
            if (iface.isFromSource()) return iface;
            ITypeBinding nested = findProjectInterface(iface, visited);
            if (nested != null) return nested;
        }
        return findProjectInterface(typeBinding.getSuperclass(), visited);
    }

    /**
     * The nearest superclass whose erasure has the given FQN, or null.
     * Walks the whole chain so an intermediate project base class does not
     * hide the framework supertype. Returns the parameterized binding, so
     * callers can read the type arguments resolved for the leaf type.
     */
    private static ITypeBinding findSuperclass(ITypeBinding type, String fqn) {
        for (ITypeBinding s = type.getSuperclass(); s != null; s = s.getSuperclass()) {
            if (fqn.equals(MethodHierarchyExtractor.fqnFromBinding(s.getErasure()))) return s;
        }
        return null;
    }

    /** Finds a direct or inherited interface by FQN. */
    private static ITypeBinding findInterface(ITypeBinding type, String fqn) {
        for (ITypeBinding iface : type.getInterfaces()) {
            if (fqn.equals(iface.getErasure().getQualifiedName())) return iface;
            ITypeBinding found = findInterface(iface, fqn);
            if (found != null) return found;
        }
        return null;
    }

    /**
     * Finds a mapper method by name + arity anywhere in the mapper's
     * hierarchy, and returns a key whose declaring class is the
     * <em>project</em> mapper FQN — so the mapper's XML statement (attached
     * by {@code trace_callees}) is found even though the method is declared
     * on the library {@code BaseMapper}.
     */
    private static MethodKey findMapperMethod(ITypeBinding mapper, String mapperFqn,
                                              String name, int arity) {
        for (IMethodBinding m : mapper.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterTypes().length == arity) {
                return new MethodKey(mapperFqn, name, arity, erasedParams(m));
            }
        }
        ITypeBinding superclass = mapper.getSuperclass();
        if (superclass != null) {
            MethodKey key = findMapperMethod(superclass, mapperFqn, name, arity);
            if (key != null) return key;
        }
        for (ITypeBinding iface : mapper.getInterfaces()) {
            MethodKey key = findMapperMethod(iface, mapperFqn, name, arity);
            if (key != null) return key;
        }
        return null;
    }

    private static List<String> erasedParams(IMethodBinding method) {
        List<String> out = new ArrayList<>();
        for (ITypeBinding pt : method.getParameterTypes()) {
            out.add(pt.getErasure().getQualifiedName());
        }
        return out;
    }
}
