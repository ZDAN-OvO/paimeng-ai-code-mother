package com.zdan.paimengaicodemother.task;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class PublishedImageManifestTest {
    private static final String PREFIX = "https://example.com/public-assets/";

    @TempDir
    Path root;

    @Test
    void recognizesExplicitImageSlotsWithoutCollectingTextCommentsOrOtherTasks() throws Exception {
        Files.writeString(root.resolve("index.html"), """
                <p>%1$splain.png</p>
                <!-- <img src="%1$scomment.png"> -->
                <script>const debug = '<img src="%1$sliteral.png">';</script>
                <template><img src="%1$sinert.png"></template>
                <a href="%1$slink.png">图片地址</a>
                <img src="%1$shero.png" srcset="%1$stile.png 2x">
                <picture><source srcset="data:image/png;base64,AAA 1x, %1$swider.png 2x"></picture>
                <div style="background-image: url('%1$sinline.png')"></div>
                <img src="%1$sprevious-task.png">
                """.formatted(PREFIX));
        Files.writeString(root.resolve("index.css"), """
                /* .comment {background-image: url('%1$scomment.png')} */
                @media (min-width: 400px) {.hero {background: url("%1$sbackground.png") center}}
                @font-face {font-family: sample; src: url('%1$sfont.png')}
                .note::before {content: 'url(%1$sliteral.png)'}
                """.formatted(PREFIX));
        Files.writeString(root.resolve("index.js.map"), "{\"src\":\"" + PREFIX + "source-map.png\"}");
        Set<String> used = urls("hero.png", "tile.png", "wider.png", "inline.png", "background.png");
        var reservations = new java.util.HashSet<>(used);
        reservations.addAll(urls("plain.png", "comment.png", "literal.png", "inert.png", "link.png",
                "font.png", "source-map.png"));
        assertThat(PublishedImageManifest.referencedUrls(root, reservations)).isEqualTo(used);
    }

    @Test
    void findsUnknownPlatformReferencesWithoutTreatingExternalImagesOrCommentsAsPlatformAssets() throws Exception {
        Files.writeString(root.resolve("index.html"), """
                <img src="%1$snew.png"><img src="https://other.example.invalid/public-assets/external.png">
                <!-- <img src="%1$scomment.png"> -->
                """.formatted(PREFIX));
        Files.writeString(root.resolve("app.js"), """
                function v(e,t=null,s=null,n=0) {
                  return {__v_%2$s:!0,type:e,props:t,shapeFlag:1,patchFlag:n,children:s};
                }
                v("img",{src:"%1$sunknown-in-vue.png"});
                """.formatted(PREFIX, "isVNode"));
        assertThat(PublishedImageManifest.referencedUrls(root, url -> url.startsWith(PREFIX)))
                .containsExactlyInAnyOrder(PREFIX + "new.png", PREFIX + "unknown-in-vue.png");
    }

    @Test
    void recognizesMinifiedVueImageNodesAndHoistedProps() throws Exception {
        Files.writeString(root.resolve("app.js"), """
                function v(e,t=null,s=null,n=0) {
                  const u={__v_%2$s:!0,type:e,props:t,shapeFlag:1,patchFlag:n,children:s};
                  return u;
                }
                function b(e,t,s,n){return o(v(e,t,s,n));}
                const x={src:"%1$shoisted.png"}, y="%1$sbound.png";
                const r=()=>b("div",null,[v("img",x),v("img",{src:y}),v("source",{srcset:"%1$swide.png 2x"})]);
                const diagnostic=()=>{console.log("img",{src:"%1$slog.png"});return {src:"%1$sother.png"};};
                const code='v("img",{src:"%1$stext.png"})';
                /* v("img",{src:"%1$scomment.png"}) */
                v("img",{src:"%1$s"+"dynamic.png"});
                """.formatted(PREFIX, "isVNode"));
        var reserved = urls("hoisted.png", "bound.png", "wide.png", "log.png", "other.png",
                "text.png", "comment.png", "dynamic.png");
        assertThat(PublishedImageManifest.referencedUrls(root, reserved))
                .isEqualTo(urls("hoisted.png", "bound.png", "wide.png"));
    }

    @Test
    void resolvesVueFactoriesExportedToLazyChunksWithoutPromotingDiagnostics() throws Exception {
        Path assets = Files.createDirectory(root.resolve("assets"));
        // 保留 Vite 产物中的压缩名、导入导出别名和工厂结构。
        Files.writeString(assets.resolve("index.js"), """
                const Wn=Symbol.for("v-stc");
                function m(e,t=null,n=null,s=0){return {__v_%1$s:!0,type:e,props:t,shapeFlag:1,patchFlag:s,children:n}}
                function me(e,t,n,s,r,i){return Fo(m(e,t,n,s,r,i,!0))}
                function Od(e,t){const n=ne(Wn,null,e);return n.staticCount=t,n}
                function d(e,t){console.log(e,t)}
                const routes=[{path:"/story",component:()=>import("./StoryView.js")}];
                export{me as a,m as b,Od as g,d as h};
                """.formatted("isVNode"));
        Files.writeString(assets.resolve("relay.mjs"), """
                export{g as staticMarkup}from"./index.js";
                """);
        Files.writeString(assets.resolve("StoryView.js"), """
                import{a as i,b as s,h as d}from"./index.js";
                import{staticMarkup as u}from"./relay.mjs";
                const h={src:"%1$shoisted.png"};
                const render=()=>i("picture",null,[
                  u('<img src="%1$sstatic.png?a=1&amp;b=2">',1),
                  s("img",h),
                  i("img",{src:"%1$sblock.png"}),
                  s("source",{srcset:"%1$swider.png 2x"}),
                ]);
                const diagnostics='<img src="%1$slog.png">';
                d(diagnostics);
                d("img",{src:"%1$slog-argument.png"});
                function deferred(e,t){return ()=>s(e,t)}
                deferred("img",{src:"%1$sdeferred.png"});
                const shadow=s=>s("img",{src:"%1$sshadow.png"});
                s("div",{src:"%1$snon-image.png"});
                export{render as default};
                """.formatted(PREFIX));
        var used = urls("static.png?a=1&b=2", "hoisted.png", "wider.png", "block.png");
        var reserved = new java.util.HashSet<>(used);
        reserved.addAll(urls("log.png", "log-argument.png", "deferred.png", "shadow.png", "non-image.png"));
        assertThat(PublishedImageManifest.referencedUrls(root, reserved)).isEqualTo(used);
        assertThat(PublishedImageManifest.referencedUrls(root, urls("static.png?a=1&b=2")))
                .isEqualTo(urls("static.png?a=1&b=2"));
    }

    private static Set<String> urls(String... names) {
        return java.util.Arrays.stream(names).map(name -> PREFIX + name)
                .collect(java.util.stream.Collectors.toSet());
    }
}
