package org.pragmatica.jbct.init;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;


class SlicePackagesTest {
    @TempDir
    Path tempDir;

    private static final String SLICE = """
        package com.example.shop.cart;

        import org.pragmatica.aether.slice.annotation.Slice;

        @Slice
        public interface Cart {}
        """;

    @Test
    void slicePackage_importedAndAnnotated_isThePackageOfTheFile() {
        assertThat(SlicePackages.slicePackage(SLICE)).isEqualTo(Option.some("com.example.shop.cart"));
    }

    @Test
    void slicePackage_wildcardImport_isRecognised() {
        assertThat(SlicePackages.slicePackage(SLICE.replace("annotation.Slice;", "annotation.*;"))).isEqualTo(Option.some("com.example.shop.cart"));
    }

    @Test
    void slicePackage_sameSimpleNameFromAnotherLibrary_isNotASlice() {
        assertThat(SlicePackages.slicePackage(SLICE.replace("org.pragmatica.aether.slice.annotation.Slice",
                                                            "other.lib.Slice"))).isEqualTo(Option.none());
    }

    @Test
    void slicePackage_importWithoutAnnotation_isNotASlice() {
        assertThat(SlicePackages.slicePackage(SLICE.replace("@Slice\n", ""))).isEqualTo(Option.none());
    }

    @Test
    void slicePackages_scansMainSources_distinctAndSorted() throws Exception {
        write("com/example/shop/checkout/Checkout.java",
              SLICE.replace("shop.cart", "shop.checkout").replace("Cart", "Checkout"));
        write("com/example/shop/cart/Cart.java", SLICE);
        write("com/example/shop/cart/CartItem.java",
              "package com.example.shop.cart;\n\nrecord CartItem(String sku) {}\n");
        assertThat(SlicePackages.slicePackages(tempDir).unwrap()).containsExactly("com.example.shop.cart",
                                                                                  "com.example.shop.checkout");
    }

    @Test
    void slicePackages_noMainSources_isEmpty() {
        assertThat(SlicePackages.slicePackages(tempDir).unwrap()).isEmpty();
    }

    @Test
    void ioPackage_noSlice_isUnderTheBasePackage() {
        assertThat(SlicePackages.ioPackage("com.example.shop", List.of())).isEqualTo("com.example.shop.io");
    }

    @Test
    void ioPackage_oneSlice_isUnderThatSlice() {
        assertThat(SlicePackages.ioPackage("com.example.shop", List.of("com.example.shop.cart"))).isEqualTo("com.example.shop.cart.io");
    }

    @Test
    void ioPackage_severalSlices_isUnderTheirLowestCommonAncestor() {
        assertThat(SlicePackages.ioPackage("com.example.shop",
                                           List.of("com.example.shop.cart", "com.example.shop.checkout"))).isEqualTo("com.example.shop.io");
        assertThat(SlicePackages.ioPackage("com.example.shop",
                                           List.of("com.example.shop.sales.cart", "com.example.shop.sales.checkout"))).isEqualTo("com.example.shop.sales.io");
    }

    private void write(String relative, String content) throws Exception {
        var file = tempDir.resolve("src/main/java").resolve(relative);

        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
