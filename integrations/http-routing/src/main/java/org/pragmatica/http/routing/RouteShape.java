package org.pragmatica.http.routing;

import java.util.List;


/// What distinguishes routes that share a base path: the base [#path()], the number of trailing segments the route
/// consumes ([#pathParamCount()], spacers included), its literal [#spacers()] and their [#spacerSlots()].
/// [RouteShapeSelector] picks among shapes by exactly these, so anything that can present them -- a [Route] in a slice's router, or a route
/// entry replicated to a node that does not host it -- resolves a request path to the same sibling (#1678).
public interface RouteShape {
    String path();

    default int pathParamCount() {
        return 0;
    }

    default List<String> spacers() {
        return List.of();
    }

    /// The position of each [#spacers()] entry among the route's trailing segments (0-based, counting real
    /// parameters), parallel to `spacers()`. EMPTY only for a [Route] built from spacer names without positions, which
    /// is matched by set membership. Deliberately without a default (#4771): every kind of candidate has to say where
    /// its positions come from, so none can drop them unnoticed.
    List<Integer> spacerSlots();
}
