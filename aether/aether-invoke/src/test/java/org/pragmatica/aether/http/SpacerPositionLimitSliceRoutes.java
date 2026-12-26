// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.util.stream.Stream;

import org.pragmatica.aether.http.adapter.ErrorMapper;
import org.pragmatica.aether.http.adapter.SliceRouter;
import org.pragmatica.aether.http.adapter.SliceRouterFactory;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.http.routing.UploadSpec;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Promise;

import static org.pragmatica.http.routing.PathParameter.aLong;
import static org.pragmatica.http.routing.PathParameter.aString;
import static org.pragmatica.http.routing.PathParameter.spacer;


/// Routes whose declared body limits differ, for the gateway's pick on a path more than one of them could serve.
public final class SpacerPositionLimitSliceRoutes {
    static final long SMALL = 4096;
    static final long LARGE = 1_000_000;

    private SpacerPositionLimitSliceRoutes() {}

    public static final class StrictFirstSlice {}

    public static final class StrictLastSlice {}

    public static final class SwappedSlice {}

    public static final class CollectionAndItemSlice {}

    private static Route<?> idThenEdit(long maxBodyBytes) {
        return Route.<String> post("/users/")
                    .withPath(aString(),
                              spacer("edit"))
                    .to((id, _) -> Promise.success(id))
                    .named("idThenEdit")
                    .withSecurity(SecurityPolicy.publicRoute())
                    .withUpload(UploadSpec.uploadSpec(false, maxBodyBytes, 0))
                    .asJson();
    }

    private static Route<?> editThenId(long maxBodyBytes) {
        return Route.<String> post("/users/")
                    .withPath(spacer("edit"),
                              aString())
                    .to((_, id) -> Promise.success(id))
                    .named("editThenId")
                    .withSecurity(SecurityPolicy.publicRoute())
                    .withUpload(UploadSpec.uploadSpec(false, maxBodyBytes, 0))
                    .asJson();
    }

    private static Route<?> collection() {
        return Route.<String> post("/users/")
                    .withoutParameters()
                    .to(_ -> Promise.success("collection"))
                    .named("collection")
                    .withSecurity(SecurityPolicy.publicRoute())
                    .withUpload(UploadSpec.uploadSpec(false, SMALL, 0))
                    .asJson();
    }

    private static Route<?> item() {
        return Route.<String> post("/users/")
                    .withPath(aLong())
                    .to(_ -> Promise.success("item"))
                    .named("item")
                    .withSecurity(SecurityPolicy.publicRoute())
                    .withUpload(UploadSpec.uploadSpec(false, LARGE, 0))
                    .asJson();
    }

    /// `/users/{id}/edit` (small) declared before `/users/edit/{id}` (large).
    public static final class StrictFirst implements RouteSource, SliceRouterFactory<StrictFirstSlice> {
        public Class<StrictFirstSlice> sliceType() {
            return StrictFirstSlice.class;
        }

        public int routeSecurityContract() {
            return SliceRouterFactory.ROUTE_SECURITY_CONTRACT;
        }

        public SliceRouter create(StrictFirstSlice slice) {
            return create(slice, JsonMapper.defaultJsonMapper());
        }

        public SliceRouter create(StrictFirstSlice slice, JsonMapper m) {
            return SliceRouter.sliceRouter(this, ErrorMapper.defaultMapper(), m);
        }

        public Stream<Route<?>> routes() {
            return Stream.of(idThenEdit(SMALL), editThenId(LARGE));
        }
    }

    /// The same two routes and limits, declared in the reverse order.
    public static final class StrictLast implements RouteSource, SliceRouterFactory<StrictLastSlice> {
        public Class<StrictLastSlice> sliceType() {
            return StrictLastSlice.class;
        }

        public int routeSecurityContract() {
            return SliceRouterFactory.ROUTE_SECURITY_CONTRACT;
        }

        public SliceRouter create(StrictLastSlice slice) {
            return create(slice, JsonMapper.defaultJsonMapper());
        }

        public SliceRouter create(StrictLastSlice slice, JsonMapper m) {
            return SliceRouter.sliceRouter(this, ErrorMapper.defaultMapper(), m);
        }

        public Stream<Route<?>> routes() {
            return Stream.of(editThenId(LARGE), idThenEdit(SMALL));
        }
    }

    /// The limits swapped: the small one is on `/users/edit/{id}`.
    public static final class Swapped implements RouteSource, SliceRouterFactory<SwappedSlice> {
        public Class<SwappedSlice> sliceType() {
            return SwappedSlice.class;
        }

        public int routeSecurityContract() {
            return SliceRouterFactory.ROUTE_SECURITY_CONTRACT;
        }

        public SliceRouter create(SwappedSlice slice) {
            return create(slice, JsonMapper.defaultJsonMapper());
        }

        public SliceRouter create(SwappedSlice slice, JsonMapper m) {
            return SliceRouter.sliceRouter(this, ErrorMapper.defaultMapper(), m);
        }

        public Stream<Route<?>> routes() {
            return Stream.of(idThenEdit(LARGE), editThenId(SMALL));
        }
    }

    /// A small collection route beside a large item route.
    public static final class CollectionAndItem implements RouteSource, SliceRouterFactory<CollectionAndItemSlice> {
        public Class<CollectionAndItemSlice> sliceType() {
            return CollectionAndItemSlice.class;
        }

        public int routeSecurityContract() {
            return SliceRouterFactory.ROUTE_SECURITY_CONTRACT;
        }

        public SliceRouter create(CollectionAndItemSlice slice) {
            return create(slice, JsonMapper.defaultJsonMapper());
        }

        public SliceRouter create(CollectionAndItemSlice slice, JsonMapper m) {
            return SliceRouter.sliceRouter(this, ErrorMapper.defaultMapper(), m);
        }

        public Stream<Route<?>> routes() {
            return Stream.of(collection(), item());
        }
    }
}
