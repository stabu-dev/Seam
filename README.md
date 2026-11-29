<div align="center">
  <img src=".github/banner.webp" alt="Seam Banner" width="960" />
  <h2>
    Seam Beta 1.1&nbsp;
    <a href="https://github.com/Anuken/Mindustry/releases/tag/v160.8"><img src="https://img.shields.io/badge/Mindustry-v160.8-2ea44f" alt="Mindustry v160.8" /></a>
    <a href="https://github.com/stabu-dev/Seam/actions/workflows/build.yml"><img src="https://github.com/stabu-dev/Seam/actions/workflows/build.yml/badge.svg" alt="Build" /></a>
    <a href="https://github.com/stabu-dev/Seam/stargazers"><img src="https://img.shields.io/github/stars/stabu-dev/Seam?style=flat" alt="GitHub stars" /></a>
  </h2>
</div>

> [!WARNING]
> Seam has been thoroughly tested, but in real modding, engine/API quirks and changes are still possible before 1.0. File bugs and suggestions on the [issues page](https://github.com/stabu-dev/Seam/issues).

Seam is a Java library mod for [Mindustry](https://github.com/Anuken/Mindustry) that lets mods run multiple fully isolated worlds inside a single game session. It works on official desktop, Android, and dedicated server builds with no custom client or engine fork.

There is no gameplay content here. Each `Context` is a complete Mindustry runtime (buildings, units, bullets, teams, waves, logic, weather, events, timers) living alongside the normal **host** world. Think of it as an analogue of Sable (the physics engine behind the "Create Aeronautics" Minecraft mod) for Mindustry: moving ships you can build on while they fly, caves, layered terrain, enclosed interiors, pocket dimensions, concurrent campaign sectors. Seam handles isolation, worker barriers, base rendering, serialization, and sync; your mod decides what those worlds mean in gameplay terms.

Mindustry keeps the active map in static globals (`Vars.world`, `Vars.state`, `Groups`, `Events`, timers, renderer state, etc.). Whenever you enter a `Context`, Seam swaps those globals out for the child world's state and restores them on exit. Inside `world.run(...)`, you write normal Mindustry code directly.

| Package | Main classes | Role |
| --- | --- | --- |
| `seam.core` | `Context`, `Lifetime`, `Binding`, `Deferred`, `Subscriptions`, `Physics`, `Scopes` | Required core: isolated worlds, disposal, per-world static slots, timer/post routing, event snapshots, physics detach. |
| `seam.client` | `WorldView`, `WorldFocus`, `WorldSound`, `WorldScene`, `WorldPlayer` | Optional per-world camera and renderer, fullscreen focus switching, pooled sound bus, Arc UI scene, and local player/control state. |
| `seam.io` | `WorldIO`, `WorldStore` | Optional uncompressed MSAV serialization, pre-validated host loading, and child worlds embedded in parent saves. |
| `seam.net` | `EntitySync` | Optional non-player sync entity and building codecs, replica interpolation, and ID retirement. |
| `seam.campaign` | `CampaignProfile`, `CampaignResearch`, `CampaignSaves` | Optional isolated campaign profiles, tech trees, and per-world save catalogs. |
| `seam.compat` | `Compat`, `Compat.Conflict` | Optional startup conflict scanner and runtime bridges for third-party Java mods. |

Everything outside `seam.core` is optional and decoupled from the other optional packages, so you can skip unused pieces or bring your own rendering, save format, networking, etc.

## Setup

**Players and servers:** grab `Seam.jar` from [Releases](https://github.com/stabu-dev/Seam/releases) (cross-platform desktop + Android) or install `stabu-dev/Seam` from the in-game Mod Browser, then keep it enabled alongside mods that depend on it. Don't drop the GitHub source `.zip` into your mods folder, it won't load. Bleeding-edge builds are attached to workflow runs on [Actions](https://github.com/stabu-dev/Seam/actions/workflows/build.yml) (unzip the `Seam` artifact to get `Seam.jar`).

**Mod developers:** declare Seam in `mod.hjson` (or `mod.json`) so Mindustry loads it before your mod:

```hjson
dependencies: [seam]
```

Add it to Gradle as `compileOnly`. Never use `implementation` for Seam or any other JAR mod: Mindustry resolves it from the game runtime, and bundling a second copy breaks classloading. You don't need Seam's `:annotations` subproject either, it is only used to compile Seam itself.

```kotlin
repositories{
    mavenCentral()
    maven("https://raw.githubusercontent.com/stabu-dev/SeamMaven/main")
    //or mavenLocal() after running ./gradlew publishToMavenLocal in Seam
}

dependencies{
    compileOnly("com.github.stabu-dev:Seam:v1.1-beta")
    //when using mavenLocal():
    //compileOnly("com.github.stabu-dev:Seam:1.1-beta")
}
```

## Example

A single-file mod (`example.BunkerMod`) that adds a 3x3 **Bunker** block with a live, persistent 16x16 interior world. Click a bunker to enter it fullscreen (including nested bunkers) or move units in and out; outer worlds stay visible through a dimmed backdrop, and every interior saves inside the host `.msav`.

Covers `Context`, `Physics.remove`, `WorldView`, `WorldFocus`, `WorldPlayer`, and `WorldStore` in one place.

<details>
<summary><b>Bunker block with a live interior</b></summary>

```java
package example;

import arc.*;
import arc.func.*;
import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.graphics.gl.*;
import arc.math.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import mindustry.*;
import mindustry.ai.types.*;
import mindustry.content.*;
import mindustry.core.*;
import mindustry.entities.*;
import mindustry.entities.units.*;
import mindustry.game.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.mod.*;
import mindustry.type.*;
import mindustry.world.*;
import seam.client.*;
import seam.core.*;
import seam.io.*;

//3x3 bunker block with a live, persistent 16x16 interior world (supports nesting and .msav saves).
public class BunkerMod extends Mod{
    //16x16 playable metalFloor + 1-tile Blocks.empty border on each side.
    static final int room = 16;
    //Center of tiles 1..room in world units (tile 0 is centered at 0).
    static final float roomCenter = (room + 1) * Vars.tilesize / 2f;
    static final float roomUnits = room * Vars.tilesize;
    //Throttle preview Bloom if too many bunkers are on screen at once (protects mobile FPS).
    static final int maxBloomPreviews = 6;

    //Premultiplied alpha for compositing transparent FBOs.
    static final Blending premul = new Blending(Gl.one, Gl.oneMinusSrcAlpha, Gl.one, Gl.oneMinusSrcAlpha);
    //Swapped in during offscreen captures to hide selection boxes and placement guides.
    static final OverlayRenderer silentOverlays = new OverlayRenderer(){
        @Override public void drawBottom(){}
        @Override public void drawTop(){}
    };

    public static WorldStore interiors;
    public static Block bunker;

    static final Seq<BunkerBlock.BunkerBuild> active = new Seq<>(false);
    static final Seq<BunkerBlock.BunkerBuild> visiblePreviews = new Seq<>(false);
    //Actions queued from inside a child world that must run in host scope (see postHost).
    static final Seq<Runnable> hostQueue = new Seq<>();
    //Focused bunker and all enclosing ancestor bunkers.
    static final ObjectSet<Context> focusChain = new ObjectSet<>();
    static final Camera backdropCam = new Camera();
    static final Mat backdropProj = new Mat();

    //Shared screen-sized FBOs for live previews and two-layer ping-pong backdrops (under = dimmed terrain, over = units/bullets/effects).
    static @Nullable FrameBuffer previewFbo, scratchFbo;
    static @Nullable FrameBuffer underA, underB, overA, overB;
    static @Nullable FrameBuffer underTex, overTex, activeUnder, activeOver;
    static @Nullable Context drawingAncestor;
    static boolean capturingBackdrop, capturingPreview, hasPreview, splittingHost, switchedToOver, syncingPause;

    @Override
    public void init(){
        //Embed all bunker worlds in the host .msav; Context::closeLater defers teardown to a clean host boundary.
        interiors = new WorldStore("example-bunkers", Context::closeLater);
        interiors.configure = (key, cfg) -> cfg.headless = Vars.headless;

        //Reattach saved interiors after load. Keys are "parentKey/pos", so sorting by '/' attaches parents before children.
        interiors.afterRead = worlds -> {
            Seq<String> keys = worlds.orderedKeys().copy();
            keys.sort((a, b) -> Integer.compare(Strings.count(a, '/'), Strings.count(b, '/')));
            for(String key : keys){
                int slash = key.lastIndexOf('/');
                int pos = Strings.parseInt(slash < 0 ? key : key.substring(slash + 1), -1);
                if(pos < 0) continue;

                Context parent = slash < 0 ? null : worlds.get(key.substring(0, slash));
                if(slash >= 0 && (parent == null || !Scopes.isReady(parent))) continue;

                BunkerBlock.BunkerBuild b = parent == null
                    ? (Vars.world.build(pos) instanceof BunkerBlock.BunkerBuild x ? x : null)
                    : parent.get(() -> Vars.world.build(pos) instanceof BunkerBlock.BunkerBuild x ? x : null);
                if(b != null){
                    b.parentWorld = parent;
                    b.registeredKey = key;
                    b.attachInterior(worlds.get(key));
                }
            }
        };

        Events.on(ResetEvent.class, e -> {
            hostQueue.clear();
            focusChain.clear();
            visiblePreviews.clear();
            active.clear();
            hasPreview = false;
        });

        //Sync pause/unpause (Space, Esc menu, dialogs) across host and all bunkers.
        Events.on(StateChangeEvent.class, BunkerMod::onStateChange);

        //Trigger.update fires before Logic.update checks isPaused(), so hostQueue drains even while paused.
        Events.run(Trigger.update, BunkerMod::flushHostQueue);

        //Step interiors after host AsyncCore & physics finish (never from updateTile(), where in-flight futures drop ticks on mobile).
        Events.run(Trigger.afterGameUpdate, () -> {
            if(!Vars.state.isPlaying() || active.isEmpty()) return;
            //Reverse loop so a bunker destroyed mid-tick can safely remove itself from active.
            for(int i = active.size - 1; i >= 0; i--){
                BunkerBlock.BunkerBuild b = active.get(i);
                if(!b.isValid() || b.interior == null || !Scopes.isReady(b.interior)) continue;

                //Map host camera into interior coords so vanilla Sound.at() attenuates naturally when unfocused.
                if(b.view != null && !WorldFocus.isFocused(b.interior) && Core.camera != null){
                    float ratio = (b.block.size * Vars.tilesize) / roomUnits;
                    b.view.camera.position.set(
                        roomCenter + (Core.camera.position.x - b.x) / ratio,
                        roomCenter + (Core.camera.position.y - b.y) / ratio
                    );
                }
                b.interior.update(Time.delta);
            }
            syncSharedTeamCounts();
        });

        //Split host backdrop capture at Layer.blockOver + 0.5f, or draw live previews during normal host rendering.
        Events.run(Trigger.draw, () -> {
            if(capturingBackdrop && activeOver != null && splittingHost){
                Draw.draw(Layer.blockOver + 0.5f, BunkerMod::switchBackdropToOver);
            }
            if(!capturingBackdrop && !capturingPreview && hasPreview && WorldFocus.current() == null){
                drawPreviewLayer();
            }
        });

        //WorldView.draw() calls Draw.sort(true) internally, so render previews in Trigger.preDraw outside Building.draw().
        Events.run(Trigger.preDraw, () -> {
            if(WorldFocus.current() == null) capturePreviews(null);
        });

        Events.on(ClientLoadEvent.class, e -> {
            if(Vars.ui == null || Vars.ui.hudGroup == null) return;
            Vars.ui.hudGroup.fill(t -> {
                t.top().marginTop(70f);
                t.visible(() -> WorldFocus.current() != null && Vars.state.isGame());
                t.button("Exit Bunker", Icon.exit, BunkerMod::exitFocused).size(180f, 44f);
            });
        });

        //Sync inner player entities and rebuild ancestor focusChain on focus switch.
        WorldFocus.onChange((prev, next) -> {
            if(prev != null){ BunkerBlock.BunkerBuild pb = findBuild(prev); if(pb != null) pb.onFocusExit(); }
            if(next != null){ BunkerBlock.BunkerBuild nb = findBuild(next); if(nb != null) nb.onFocusEnter(); }
            focusChain.clear();
            for(Context c = next; c != null && focusChain.size < 16; ){
                focusChain.add(c);
                BunkerBlock.BunkerBuild b = findBuild(c);
                c = b == null ? null : b.parentWorld;
            }
        });

        //Runs in host scope right before Renderer.update() while a child world is focused.
        WorldFocus.onBeforeRender(focused -> {
            flushHostQueue();
            if(Vars.state.isGame() && Scopes.isReady(focused)){
                BunkerBlock.BunkerBuild fb = findBuild(focused);
                if(fb != null){
                    boolean deadNoCore = focused.get(() -> Vars.player != null && Vars.player.dead() && Vars.player.bestCore() == null);
                    //Bunkers have no CoreBlock: return to host on death or unitClear so the player can respawn cleanly.
                    if(deadNoCore && fb.hadPlayerUnit){
                        fb.hadPlayerUnit = false;
                        WorldFocus.set(null);
                        if(Vars.player != null && !Vars.player.isAdded()) Vars.player.add();
                        return;
                    }
                    if(!deadNoCore) fb.hadPlayerUnit = true;
                }
            }
            if(!Vars.headless && Vars.state.isGame() && Scopes.isReady(focused)) captureBackdropChain(focused);
        });
    }

    @Override
    public void loadContent(){
        bunker = new BunkerBlock("bunker"){{
            requirements(Category.effect, ItemStack.with(Items.copper, 50));
            size = 3;
            health = 450;
            //Required for Block.hasBuilding() to stay true without update = true.
            destructible = true;
            solid = true;
            configurable = true;
        }};
    }

    //Core.app.post() inside a child world routes back into that child world; use hostQueue for host-only work.
    static void postHost(Runnable task){ hostQueue.add(task); }

    static void flushHostQueue(){
        if(hostQueue.isEmpty()) return;
        Seq<Runnable> copy = hostQueue.copy();
        hostQueue.clear();
        copy.each(Runnable::run);
    }

    static @Nullable BunkerBlock.BunkerBuild findBuild(Context w){ return active.find(b -> b.interior == w); }
    static boolean isFocusable(@Nullable Context w){ return w != null && Scopes.isReady(w) && WorldView.attached(w) && WorldPlayer.attached(w); }

    static @Nullable Unit currentUnit(@Nullable Context w){
        Prov<Unit> read = () -> Vars.player != null && !Vars.player.dead() ? Vars.player.unit() : null;
        return w == null ? read.get() : (Scopes.isReady(w) ? w.get(read) : null);
    }

    static void exitFocused(){
        Context cur = WorldFocus.current();
        if(cur == null) return;
        BunkerBlock.BunkerBuild b = findBuild(cur);
        if(b != null) b.exitFocus(); else WorldFocus.clear();
    }

    //Use blocking run() (not tryRun()) so a one-shot unpause event is never silently dropped.
    static void onStateChange(StateChangeEvent e){
        if(syncingPause || (e.to != GameState.State.playing && e.to != GameState.State.paused)) return;
        GameState.State to = e.to;
        postHost(() -> {
            syncingPause = true;
            try{
                if(Vars.state.isGame() && Vars.state.getState() != to) Vars.state.set(to);
                for(BunkerBlock.BunkerBuild b : active){
                    if(b.interior != null && Scopes.isReady(b.interior)){
                        b.interior.run(() -> { if(Vars.state.getState() != to) Vars.state.set(to); });
                    }
                }
            }finally{ syncingPause = false; }
        });
    }

    //Render visible bunkers of the focused world into a shared screen-sized FBO (native Bloom, zero clipping).
    static void capturePreviews(@Nullable Context owner){
        if(Vars.headless || !Vars.state.isGame() || capturingBackdrop || capturingPreview || Core.camera == null) return;

        visiblePreviews.clear();
        float camX = Core.camera.position.x, camY = Core.camera.position.y;
        float camW = Core.camera.width, camH = Core.camera.height;
        //16-tile cull margin keeps off-edge lasers/bullets visible.
        float halfW = camW / 2f + 128f, halfH = camH / 2f + 128f;
        for(BunkerBlock.BunkerBuild b : active){
            if(b.parentWorld != owner || !b.isValid() || b.view == null || b.interior == null
                || !Scopes.isReady(b.interior) || WorldFocus.isFocused(b.interior) || focusChain.contains(b.interior)) continue;
            if(Math.abs(b.x - camX) <= halfW && Math.abs(b.y - camY) <= halfH) visiblePreviews.add(b);
        }
        hasPreview = !visiblePreviews.isEmpty();
        if(!hasPreview) return;

        int sw = Math.max(1, Core.graphics.getWidth()), sh = Math.max(1, Core.graphics.getHeight());
        previewFbo = ensureFbo(previewFbo, sw, sh);
        boolean multi = visiblePreviews.size > 1;
        if(multi) scratchFbo = ensureFbo(scratchFbo, sw, sh);
        boolean disableBloom = visiblePreviews.size > maxBloomPreviews;

        Mat prevProj = new Mat(Draw.proj());
        capturingPreview = true;
        try{
            Draw.flush();
            if(multi){
                previewFbo.begin(Color.clear);
                previewFbo.end();
            }
            for(BunkerBlock.BunkerBuild b : visiblePreviews){
                float ratio = (b.block.size * Vars.tilesize) / roomUnits;
                float ix = roomCenter + (camX - b.x) / ratio;
                float iy = roomCenter + (camY - b.y) / ratio;
                float iw = camW / ratio, ih = camH / ratio;
                FrameBuffer target = multi ? scratchFbo : previewFbo;

                Draw.flush();
                target.begin(Color.clear);
                try{
                    b.interior.run(() -> {
                        b.view.camera.position.set(ix, iy);
                        b.view.camera.resize(iw, ih);
                        renderOffscreen(disableBloom, b.view::tryDraw);
                    });
                    Draw.flush();
                }finally{
                    target.end();
                }

                if(multi){
                    scratchFbo.getTexture().setFilter(Texture.TextureFilter.nearest);
                    previewFbo.begin();
                    try{
                        Draw.proj(0f, 0f, sw, sh);
                        Blending prev = Draw.getBlend();
                        Draw.blend(premul);
                        Draw.color(Color.white);
                        Draw.rect(Draw.wrap(scratchFbo.getTexture()), sw / 2f, sh / 2f, sw, -sh);
                        Draw.flush();
                        Draw.blend(prev);
                    }finally{
                        previewFbo.end();
                    }
                }
            }
        }finally{
            capturingPreview = false;
            Draw.proj(prevProj);
            Draw.reset();
        }
    }

    //Draw previewFbo directly on Draw.rect (not inside Draw.draw) because SpriteBatch.setBlending() does not flush.
    static void drawPreviewLayer(){
        if(previewFbo == null || previewFbo.isDisposed() || Core.camera == null) return;
        previewFbo.getTexture().setFilter(Texture.TextureFilter.nearest);
        float prevZ = Draw.z();
        Blending prev = Draw.getBlend();
        Draw.z(Layer.blockOver);
        Draw.blend(premul);
        Draw.color(Color.white);
        Draw.rect(Draw.wrap(previewFbo.getTexture()), Core.camera.position.x, Core.camera.position.y, Core.camera.width, -Core.camera.height);
        Draw.blend(prev);
        Draw.z(prevZ);
        Draw.reset();
    }

    //Mid-flush split at Layer.blockOver + 0.5f: dim terrain/blocks in activeUnder, then redirect units/effects to activeOver.
    static void switchBackdropToOver(){
        if(activeUnder == null || activeOver == null || switchedToOver) return;
        Draw.flush();
        int sw = activeUnder.getWidth(), sh = activeUnder.getHeight();
        backdropProj.set(Draw.proj());
        try{
            Draw.proj(0f, 0f, sw, sh);
            Draw.color(0f, 0f, 0f, 0.22f);
            Fill.rect(sw / 2f, sh / 2f, sw, sh);
            Draw.flush();
        }finally{ Draw.proj(backdropProj); Draw.reset(); }
        activeUnder.end();
        activeOver.begin(Color.clear);
        switchedToOver = true;
    }

    //Composite dimmed outer terrain (over = false) or outer units/bullets/effects (over = true).
    static void drawBackdrop(FrameBuffer fbo, boolean over){
        if(fbo == null || fbo.isDisposed() || Core.camera == null) return;
        fbo.getTexture().setFilter(Texture.TextureFilter.linear);
        float prevZ = Draw.z();
        Blending prev = Draw.getBlend();
        Draw.z(over ? Layer.effect + 5f : Layer.floor - 1f);
        if(over) Draw.blend(premul);
        Draw.color(Color.white);
        //Negative height flips OpenGL's bottom-up FBO texture.
        Draw.rect(Draw.wrap(fbo.getTexture()), Core.camera.position.x, Core.camera.position.y, Core.camera.width, -Core.camera.height);
        if(over) Draw.blend(prev);
        Draw.z(prevZ);
        Draw.reset();
    }

    //Hide overlays during offscreen captures; optionally disable Bloom when throttling previews.
    static void renderOffscreen(boolean disableBloom, Runnable draw){
        OverlayRenderer prevOv = Vars.renderer.overlays;
        Bloom prevBloom = Vars.renderer.bloom;
        Reflect.set(Renderer.class, Vars.renderer, "overlays", silentOverlays);
        if(disableBloom) Vars.renderer.bloom = null;
        try{ draw.run(); }
        finally{
            if(disableBloom) Vars.renderer.bloom = prevBloom;
            Reflect.set(Renderer.class, Vars.renderer, "overlays", prevOv);
        }
    }

    record Pass(@Nullable Context world, float x, float y, float w, float h){}

    //Capture enclosing worlds from host down to the immediate parent into underTex/overTex, matched 1:1 to interior zoom.
    static void captureBackdropChain(Context focused){
        BunkerBlock.BunkerBuild fb = findBuild(focused);
        if(fb == null || fb.view == null) return;
        int sw = Math.max(1, Core.graphics.getWidth()), sh = Math.max(1, Core.graphics.getHeight());
        underA = ensureFbo(underA, sw, sh); underB = ensureFbo(underB, sw, sh);
        overA = ensureFbo(overA, sw, sh); overB = ensureFbo(overB, sw, sh);

        //Predict this frame's lerped camerascale (onBeforeRender fires before Renderer.update) to avoid 1-frame zoom lag.
        float scale = focused.get(() -> {
            float target = Mathf.clamp(Vars.renderer.targetscale, Vars.renderer.minScale(), Vars.renderer.maxScale());
            float s = Mathf.lerpDelta(Vars.renderer.camerascale, target, 0.1f);
            return Math.max(0.01f, Mathf.equal(s, target, 0.001f) ? target : s);
        });

        //Walk up parent worlds, shrinking the viewport by (block footprint / roomUnits) at each level.
        float cx = fb.view.camera.position.x, cy = fb.view.camera.position.y, cw = sw / scale, ch = sh / scale;
        Seq<Pass> chain = new Seq<>();
        for(BunkerBlock.BunkerBuild cur = fb; cur != null && chain.size < 16; ){
            float ratio = (cur.block.size * Vars.tilesize) / roomUnits;
            cx = cur.x + (cx - roomCenter) * ratio; cy = cur.y + (cy - roomCenter) * ratio;
            cw *= ratio; ch *= ratio;
            chain.add(new Pass(cur.parentWorld, cx, cy, cw, ch));
            cur = cur.parentWorld == null ? null : findBuild(cur.parentWorld);
        }

        //Render outermost ancestor first, ping-ponging A/B FBO pairs.
        FrameBuffer wUnder = underA, wOver = overA, pUnder = null, pOver = null;
        Mat prevProj = new Mat(Draw.proj());
        capturingBackdrop = true; underTex = null; overTex = null;
        try{
            for(int i = chain.size - 1; i >= 0; i--){
                Pass p = chain.get(i);
                underTex = pUnder; overTex = pOver;
                drawingAncestor = p.world; splittingHost = p.world == null;
                activeUnder = wUnder; activeOver = wOver; switchedToOver = false;

                Draw.flush();
                wUnder.begin(Color.black);
                try{
                    if(p.world == null){
                        Camera prevCam = Core.camera;
                        backdropCam.position.set(p.x, p.y); backdropCam.resize(p.w, p.h);
                        try{ Core.camera = backdropCam; renderOffscreen(false, Vars.renderer::draw); Draw.flush(); }
                        finally{ Core.camera = prevCam; }
                    }else if(Scopes.isReady(p.world)){
                        WorldView pv = WorldView.of(p.world);
                        if(pv == null) continue;
                        float ox = pv.camera.position.x, oy = pv.camera.position.y, ow = pv.camera.width, oh = pv.camera.height;
                        try{
                            pv.camera.position.set(p.x, p.y); pv.camera.resize(p.w, p.h);
                            p.world.run(() -> renderOffscreen(false, pv::draw));
                            Draw.flush();
                        }finally{ pv.camera.position.set(ox, oy); pv.camera.resize(ow, oh); }
                    }
                }finally{
                    if(switchedToOver) wOver.end(); else wUnder.end();
                    activeUnder = null; activeOver = null;
                }

                pUnder = wUnder; pOver = switchedToOver ? wOver : null; switchedToOver = false;
                wUnder = (wUnder == underA) ? underB : underA; wOver = (wOver == overA) ? overB : overA;
            }
        }finally{
            drawingAncestor = null; splittingHost = false; capturingBackdrop = false;
            Draw.proj(prevProj); Draw.reset();
        }
        underTex = pUnder; overTex = pOver;
    }

    static FrameBuffer ensureFbo(@Nullable FrameBuffer fbo, int w, int h){
        if(fbo == null) return new FrameBuffer(w, h);
        fbo.resize(w, h);
        return fbo;
    }

    //Sum live units across host and all bunkers and mirror host unitCap into coreless interiors.
    static void syncSharedTeamCounts(){
        int n = Vars.content.units().size;
        int[][] counts = new int[Team.all.length][];
        int[] sums = new int[Team.all.length], caps = new int[Team.all.length];

        Runnable add = () -> Groups.unit.each(u -> !u.dead, u -> {
            int tid = u.team.id;
            if(counts[tid] == null) counts[tid] = new int[n];
            counts[tid][u.type.id]++; sums[tid]++;
        });
        add.run();
        for(BunkerBlock.BunkerBuild b : active) if(b.isValid() && b.interior != null && Scopes.isReady(b.interior)) b.interior.run(add);
        for(int tid = 0; tid < Team.all.length; tid++) if(counts[tid] != null) caps[tid] = Team.all[tid].data().unitCap;

        Runnable apply = () -> {
            for(int tid = 0; tid < Team.all.length; tid++){
                if(counts[tid] == null) continue;
                Teams.TeamData td = Team.all[tid].data();
                if(td.typeCounts == null || td.typeCounts.length != n) td.typeCounts = new int[n];
                System.arraycopy(counts[tid], 0, td.typeCounts, 0, n);
                td.unitCount = sums[tid];
                if(Context.current() != null){
                    td.unitCap = caps[tid];
                    Vars.state.rules.unitCapVariable = false;
                    Vars.state.rules.unitCap = Math.max(caps[tid], 16);
                }
            }
        };
        apply.run();
        for(BunkerBlock.BunkerBuild b : active) if(b.isValid() && b.interior != null && Scopes.isReady(b.interior)) b.interior.run(apply);
    }

    //Exclude turret proxies, tethered drones, timed missiles, and internal units.
    static boolean canTransfer(@Nullable Unit u){
        return u != null && !u.dead() && u.isAdded()
            && !(u instanceof BlockUnitc) && !(u instanceof BuildingTetherc) && !(u instanceof TimedKillc)
            && !u.type.internal;
    }

    //Move a live Unit instance between worlds (null = host) without cloning. Must run in host scope.
    public static void transferUnit(@Nullable Context from, @Nullable Context to, Unit unit, float x, float y, float rot){
        if(!canTransfer(unit) || from == to) return;
        boolean[] wasPlayer = {false};

        Runnable detach = () -> {
            wasPlayer[0] = unit.isPlayer() && unit.getPlayer() == Vars.player;
            if(unit.isPlayer()){
                Player p = unit.getPlayer();
                p.clearUnit();
                //Detach source Player so Player.update() does not spawn a duplicate core unit.
                if(wasPlayer[0] && p.isAdded()) p.remove();
            }
            unit.clearBuilding();
            if(unit.controller() instanceof CommandAI cmd){ cmd.targetPos = null; cmd.attackTarget = null; }
            else if(unit.controller() instanceof AIController) unit.resetController();
            //Always call Physics.remove() while the source world is active and before unit.remove().
            Physics.remove(unit);
            if(unit.isAdded()) unit.remove();
            if(unit.trail != null) unit.trail.clear();
        };

        Runnable attach = () -> {
            unit.id(EntityGroup.nextId());
            unit.set(x, y); unit.rotation = rot; unit.vel.setZero();
            unit.updateLastPosition();
            //Bypass unitCap check during Unit.add() in case caps have not synced yet this frame.
            boolean prevCore = unit.spawnedByCore();
            unit.spawnedByCore(true);
            try{ unit.add(); } finally{ unit.spawnedByCore(prevCore); }

            if(wasPlayer[0] && Vars.player != null){
                Vars.player.team(unit.team);
                if(!Vars.player.isAdded()) Vars.player.add();
                //Reset switch-guards so re-possessing the same Unit instance is not ignored.
                Vars.player.justSwitchFrom = Vars.player.justSwitchTo = null;
                Vars.player.unit(unit); Vars.player.set(x, y);
                if(Core.camera != null) Core.camera.position.set(x, y);
            }
        };

        if(from == null) detach.run(); else from.run(detach);
        if(to == null) attach.run(); else to.run(attach);
    }

    public static class BunkerBlock extends Block{
        public BunkerBlock(String name){
            super(name);
            buildType = BunkerBuild::new;
        }

        public class BunkerBuild extends Building{
            public @Nullable Context parentWorld, interior;
            public @Nullable WorldView view;
            public @Nullable Player innerPlayer;
            public @Nullable String registeredKey;
            boolean hadPlayerUnit;

            @Override
            public void placed(){
                super.placed();
                if(interior != null) return;
                //Context.current() is null on host, or the enclosing bunker's Context when nested.
                parentWorld = Context.current();
                if(parentWorld != null) postHost(this::createInteriorOnHost); else createInteriorOnHost();
            }

            void createInteriorOnHost(){
                if(interior != null || !isValid() || (parentWorld != null && !Scopes.isReady(parentWorld))) return;
                //Keep default FogControl (with rules.fog = false): vanilla block deconstruction queries it.
                Context world = new Context(cfg -> cfg.headless = Vars.headless);
                int mapSize = room + 2;
                GameState.State hostState = Vars.state.getState();

                world.run(() -> {
                    Vars.world.loadGenerator(mapSize, mapSize, tiles -> {
                        tiles.fill();
                        for(int tx = 0; tx < mapSize; tx++) for(int ty = 0; ty < mapSize; ty++){
                            boolean margin = tx == 0 || ty == 0 || tx == mapSize - 1 || ty == mapSize - 1;
                            tiles.getn(tx, ty).setFloor((margin ? Blocks.empty : Blocks.metalFloor).asFloor());
                        }
                    });
                    Vars.logic.play();
                    Vars.state.set(hostState == GameState.State.paused ? GameState.State.paused : GameState.State.playing);
                    Vars.state.teams.updateTeamStats();
                });

                registeredKey = makeStoreKey();
                interiors.put(registeredKey, world);
                attachInterior(world);
            }

            public void attachInterior(Context world){
                interior = world;
                Rules hostRules = Vars.state.rules;
                int hostCap = Math.max(team.data().unitCap, 16);

                world.run(() -> {
                    Rules r = hostRules.copy();
                    r.fog = false;
                    r.borderDarkness = false;
                    r.unitCapVariable = false;
                    r.unitCap = hostCap;
                    Vars.state.rules = r;
                    team.data().unitCap = hostCap;

                    Events.on(StateChangeEvent.class, BunkerMod::onStateChange);

                    Events.run(Trigger.preDraw, () -> {
                        if(WorldFocus.isFocused(world)) capturePreviews(world);
                    });

                    Events.run(Trigger.draw, () -> {
                        if(capturingBackdrop && activeOver != null && drawingAncestor == world){
                            Draw.draw(Layer.blockOver + 0.5f, BunkerMod::switchBackdropToOver);
                        }
                        if(underTex != null && (capturingBackdrop ? drawingAncestor == world : WorldFocus.isFocused(world))){
                            drawBackdrop(underTex, false);
                            if(overTex != null) drawBackdrop(overTex, true);
                        }
                        if(!capturingBackdrop && !capturingPreview && hasPreview && WorldFocus.isFocused(world)){
                            drawPreviewLayer();
                        }
                    });
                });

                if(!active.contains(this, true)) active.add(this);
                if(!Vars.headless){
                    view = WorldView.attach(world);
                    //Transparent clear so the 1-tile empty border lets outer worlds show through.
                    view.clearColor.set(0f, 0f, 0f, 0f);
                    innerPlayer = WorldPlayer.attach(world);
                    innerPlayer.team(team);
                }
            }

            //Clamp exit point inside parent room for nested bunkers (flip above block if near bottom wall).
            float exitX(boolean nested){ return nested ? Mathf.clamp(x, 2.5f * Vars.tilesize, (room - 1.5f) * Vars.tilesize) : x; }

            float exitY(boolean nested){
                float ey = y - size * Vars.tilesize;
                if(!nested) return ey;
                float min = 2.5f * Vars.tilesize, max = (room - 1.5f) * Vars.tilesize;
                return Mathf.clamp(ey < min ? y + size * Vars.tilesize : ey, min, max);
            }

            void onFocusEnter(){
                if(interior == null || !Scopes.isReady(interior)) return;
                interior.run(() -> {
                    if(innerPlayer != null){ innerPlayer.team(team); if(!innerPlayer.isAdded()) innerPlayer.add(); }
                    Vars.renderer.camerascale = Vars.renderer.targetscale = 4f;
                });
            }

            void onFocusExit(){
                hadPlayerUnit = false;
                if(interior != null && Scopes.isReady(interior) && innerPlayer != null){
                    interior.run(() -> { innerPlayer.clearUnit(); innerPlayer.remove(); });
                }
            }

            public void enter(){
                if(interior == null || view == null || !Scopes.isReady(interior)) return;
                Context src = WorldFocus.current(), dst = interior;
                Runnable act = () -> {
                    if(!Scopes.isReady(dst)) return;
                    Unit u = currentUnit(src);
                    //Handle bunkers placed inside another mod's non-focusable Seam world (e.g. a moving deck).
                    Context unitSrc = (src == null && u != null && parentWorld != null && Scopes.isReady(parentWorld)
                        && parentWorld.get(() -> Groups.unit.getByID(u.id) == u)) ? parentWorld : src;
                    //Transfer before WorldFocus.set() so source player ownership is still intact.
                    if(canTransfer(u)) transferUnit(unitSrc, dst, u, roomCenter, roomCenter, 90f);
                    else dst.run(() -> { if(Vars.player != null) Vars.player.set(roomCenter, roomCenter); if(Core.camera != null) Core.camera.position.set(roomCenter, roomCenter); });
                    WorldFocus.set(dst);
                };
                if(Context.current() != null) postHost(act); else act.run();
            }

            public void exitFocus(){
                if(interior == null) return;
                Context src = interior;
                Context unitDst = parentWorld != null && Scopes.isReady(parentWorld) ? parentWorld : null;
                Context focusDst = isFocusable(unitDst) ? unitDst : null;
                float ex = exitX(focusDst != null), ey = exitY(focusDst != null);

                Runnable act = () -> {
                    Unit u = currentUnit(src);
                    if(canTransfer(u)) transferUnit(src, unitDst, u, ex, ey, 270f);
                    WorldFocus.set(focusDst);
                    //Always restore host Vars.player so exiting while dead or from a turret never soft-locks respawn.
                    if(focusDst == null && Vars.player != null && !Vars.player.isAdded()) Vars.player.add();
                    if(unitDst != null && focusDst == null && u != null && !u.dead() && Vars.player != null){
                        Vars.player.team(u.team); Vars.player.unit(u);
                    }
                };
                if(Context.current() != null) postHost(act); else act.run();
            }

            @Override
            public void draw(){
                if(WorldFocus.isFocused(interior) || focusChain.contains(interior)) return;
                if(interior != null && Scopes.isReady(interior) && !capturingBackdrop && !capturingPreview
                    && hasPreview && parentWorld == WorldFocus.current()) return;
                super.draw();
            }

            @Override
            public void buildConfiguration(Table table){
                table.button(Icon.play, this::enter).size(40f).tooltip("Enter bunker");
                table.button(Icon.download, () -> {
                    if(interior == null || !Scopes.isReady(interior)) return;
                    Unit u = Units.closest(team, x, y, 80f, e -> !e.isPlayer() && e.type.allowedInPayloads && canTransfer(e));
                    if(u == null) return;
                    Context src = Context.current();
                    Runnable move = () -> transferUnit(src, interior, u, roomCenter, roomCenter, u.rotation);
                    if(src != null) postHost(move); else move.run();
                }).size(40f).tooltip("Pull nearby unit inside");
                table.button(Icon.upload, () -> {
                    if(interior == null || !Scopes.isReady(interior)) return;
                    Context dst = Context.current();
                    Unit u = interior.get(() -> Groups.unit.find(e -> !e.isPlayer() && e.type.allowedInPayloads && canTransfer(e)));
                    if(u == null) return;
                    float ex = exitX(dst != null), ey = exitY(dst != null);
                    Runnable move = () -> transferUnit(interior, dst, u, ex, ey, u.rotation);
                    if(dst != null) postHost(move); else move.run();
                }).size(40f).tooltip("Eject unit out");
            }

            @Override
            public void onRemoved(){
                super.onRemoved();
                Context closing = interior, dest = parentWorld;
                String key = registeredKey;
                interior = null; view = null; innerPlayer = null; registeredKey = null;
                active.remove(this, true);
                if(closing == null) return;

                Runnable cleanup = () -> {
                    //Exit focus before closing if the player is inside this bunker or any nested child of it.
                    if(WorldFocus.isFocused(closing) || focusChain.contains(closing)){
                        Context target = isFocusable(dest) ? dest : null;
                        WorldFocus.set(target);
                        if(target == null && Vars.player != null && !Vars.player.isAdded()) Vars.player.add();
                    }
                    if(key != null) interiors.remove(key);
                    closing.closeLater();
                };
                if(Context.current() != null) postHost(cleanup); else cleanup.run();
            }

            //Hierarchical WorldStore key: "pos" on host, "parentKey/pos" when nested.
            String makeStoreKey(){
                BunkerBuild pb = parentWorld == null ? null : findBuild(parentWorld);
                String base = parentWorld == null ? String.valueOf(pos())
                    : (pb != null && pb.registeredKey != null ? pb.registeredKey + "/" + pos()
                        : "ext-" + System.identityHashCode(parentWorld) + "/" + pos());
                String key = base;
                for(int n = 1; interiors.get(key) != null; n++) key = base + "#" + n;
                return key;
            }
        }
    }
}
```

</details>

## Core API (`seam.core`)

Every `Context` is bound to Mindustry's main thread. Creating, entering, updating, or disposing one from another thread throws. `Context.current()` returns the currently installed child world, or `null` when you are on the host.

### `Context`, `Context.Config`, and `Lifetime`

Key `Context.Config` options:

| Field | Default | Notes |
| --- | --- | --- |
| `world`, `state` | `World::new`, `GameState::new` | Required; returning `null` throws. |
| `asyncCore`, `spawner`, `indexer`, `pathfinder`, `controlPath`, `fogControl`, `logic`, `deferred` | Native constructors | Returning `null` skips that subsystem in the child world. |
| `before` | No-op | Runs in the caller scope before the first entry. Use for `Binding` setup. |
| `after` | No-op | Runs inside the new world after native services exist. Use for map setup, rules, and `onDispose`. |
| `updateLogic` | `null` | Replaces the native logic tick inside `update(float)` while keeping clock scoping and worker barriers. |
| `headless` | `true` | Skips visual effects, sounds, and renderer updates. Always `true` on servers. |
| `localSimulation` | `false` | Allows `update(float)` on a client connected to a server without touching host networking. |
| `broadcast` | Drops packets | Server-side receiver `(packet, reliable, except)` for packets broadcast while this world is installed. |

Lifecycle rules:
- **Execution:** `run(Runnable)` and `get(Prov)` enter the world and restore the previous scope on exit. `update(float delta)` steps one frame in delta ticks (static or paused worlds don't need `update` called). `tryRun` and `tryUpdate` return `false` without entering if pending async work would block. Prefer stepping child worlds from `Trigger.update` or `Trigger.afterGameUpdate` rather than inside `Building.updateTile()` or `Unit.update()`, where host `AsyncCore` futures are still in flight (which causes `tryUpdate` to drop ticks on slower devices).
- **Disposal:** `Lifetime` (usable with `try-with-resources`) and `world.own(Disposable)` release host-owned resources in reverse registration order, interleaved with `world.onDispose(Runnable)` (which runs inside the world after workers stop and before entities, timers, and events clear). Call `dispose()` or `close()` from the host when no child context is active, or `closeLater()` from inside a child callback to defer teardown to the next clean host boundary.
- **Failure safety:** if construction throws partway through, Seam rolls the partial world back at the enclosing host boundary. If exit capture fails, Seam marks that context unusable; if restoring host state fails, Seam locks further entry so corrupted globals cannot leak.
- **Global hooks:** `Context.onBeforeCreate(Runnable)`, `Context.onCreate(before, after)`, and `Context.inheritChunks(filter)` let libraries hook every new context; each returns a `Disposable` handle.

### Moving units (`Physics`)

A live `Unit` can move between worlds as the exact same Java instance, keeping its ID, health, armor, payloads, and custom fields without cloning it. Always call `Physics.remove(unit)` while the source world is installed and before `unit.remove()`, then `unit.add()` in the destination world. `Physics.remove` drains pending async work first, so it is safe during normal updates. Coordinates are world-local and references into the old world (such as linked buildings or controllers) are not rewritten for you.

### Mod state, events, and deferred work

Most mods keep runtime state in static fields. `Binding<T>` turns any static slot into per-world storage without changing how the rest of your code reads or writes it. Register one binding per static slot once at startup in host scope:

```java
import seam.core.*;

public class BunkerHeat{
    public static float ambient = 0f;

    public static final Binding<Float> binding =
        new Binding<>(() -> ambient, value -> ambient = value);
}

var world = new Context(config -> {
    config.before = ctx -> BunkerHeat.binding.own(ctx, 25f);
});
```

Unconfigured worlds keep seeing host storage, so existing code keeps working until it opts in. `own(world, value)` gives `world` a fresh cell (existing aliases keep their previous cell), `share(world, other)` aliases `other`'s current cell (`null` selects host storage), `inherit(world)` returns `world` to host storage, and `isOwned(world)` checks whether a world has its own cell.

Because `Events.events` swaps per world, host listeners do not fire inside child worlds unless attached. `Subscriptions` captures a frozen snapshot of matching listeners from the installed registry (keys are event classes or `Trigger`s):

```java
import mindustry.game.EventType.*;
import seam.core.*;

Subscriptions combatEvents = Subscriptions.capture(
    (type, listener) -> type == UnitDestroyEvent.class || type == BlockDestroyEvent.class
);

var world = new Context(config -> {
    config.after = ctx -> combatEvents.attach();
});

world.run(combatEvents::detach);
```

Listeners registered on the host after `capture` are not included, and calling `attach()` twice registers them twice. `Subscriptions.listeners(type)` and `Subscriptions.replay(type, from, event)` are exposed if you need to replay newly added listeners manually.

`Core.app.post`, `Timer` queues, and tasks routed through `Deferred` are automatically bound to the world that scheduled them and canceled when that world is disposed. Work posted for the host from inside a child world waits until host scope resumes.

```java
import arc.*;
import arc.util.*;
import mindustry.*;
import seam.core.*;

//enroll a Timer created before Seam installed its hooks (even if already stopped)
Deferred.enroll(myTimer);

//label off-thread work so posts/timers belong to world (does not install globals on this thread)
executor.execute(world.deferred.background(() -> {
    float nextHeat = computeHeat();
    Core.app.post(() -> BunkerHeat.ambient = nextHeat);
}));

//single-use main-thread callback that cancels automatically if world is disposed first
Runnable onReady = world.deferred.wrap(() -> Vars.state.rules.ambientLight.a = 0.7f);
```

If your mod creates timers very early during init, call `Context.initHooks()` before the first context exists (Seam also calls it in `Seam#init()`).

## Optional Modules

<details>
<summary><b>Client rendering, audio, UI, and player (<code>seam.client</code>)</b></summary>

Child worlds are headless by default (`config.headless = true`). For a world you want to render or interact with, set `config.headless = false` and attach only the client pieces you need. All client classes are host-thread only and expose a static `attached(Context)` check (except `WorldFocus`, which tracks the active fullscreen world).

```java
import arc.scene.ui.*;
import seam.client.*;
import seam.core.*;

var world = new Context(config -> config.headless = false);
var view = WorldView.attach(world);
var sound = WorldSound.attach(world);
var scene = WorldScene.attach(world);
var player = WorldPlayer.attach(world);

world.run(() -> sound.addAmbientSource(myAmbient));
scene.run(() -> new Dialog("Bunker Controls").show());
```

- **`WorldView`** isolates `Core.camera`, `camerascale` / `targetscale`, `clearColor`, and the `Vars.renderer` sub-renderers (`BlockRenderer`, `FogRenderer`, `MinimapRenderer`, `OverlayRenderer`, `LightRenderer`). Use `WorldView.of(world)` to look up an attached view, and set `view.clearColor.set(0f, 0f, 0f, 0f)` for transparent FBO rendering. On `attach`, it replays missed `ClientLoadEvent` and `WorldLoadEvent` listeners so attaching after map load works cleanly. Call `draw()` / `tryDraw()` outside `Draw.sort(true)` (e.g., `Trigger.preDraw`, `Trigger.postDraw`, or `Trigger.uiDrawEnd`). GPU buffers and caches are released automatically on context disposal.
- **`WorldFocus`** switches full-screen rendering, camera, HUD, and input (`FocusMultiplexer`) to a displayed child world that has `WorldView` and `WorldPlayer` attached (`WorldFocus.set(world)` / `WorldFocus.set(null)`), with `WorldFocus.current()`, `WorldFocus.isFocused(world)`, `WorldFocus.onChange(...)`, and `WorldFocus.onBeforeRender(...)` hooks.
- **`WorldSound`** gives a non-headless world an isolated audio bus for looping and ambient sounds while music and UI sounds remain on the host. It hooks `Trigger.update` and `ResetEvent` inside the world (you can also call `sound.update()` manually on the main thread) and pools instances across world lifecycles so native OpenAL filter allocations stay bounded.
- **`WorldScene`** wraps an Arc `Scene` and `InputProcessor`, loads UI styles inside the world, and enters the world around `run`, `get`, `draw`, and input callbacks.
- **`WorldPlayer`** isolates `Vars.player`, `controlledType`, and `controlGroups` so a displayed world has its own unit selection and control instead of borrowing the host player.

</details>

<details>
<summary><b>Saving and loading (<code>seam.io</code>)</b></summary>

`WorldIO` serializes the installed world to uncompressed MSAV bytes and restores it into a fresh context:

```java
import seam.core.*;
import seam.io.*;

byte[] bytes = world.get(WorldIO::write);

//headless restore: host camera, player, and control groups stay untouched
Context headless = WorldIO.read(bytes);

//displayed restore: sets config.headless = false and applies saved camera/player metadata
Context displayed = WorldIO.read(bytes, config -> {
    config.fogControl = () -> null;
}, true);
```

When loading host saves that may contain Seam data, call `WorldIO.loadHost(file)` instead of raw `SaveIO.load`. It validates the compressed header, metadata, and full zlib stream before clearing live host state, so a truncated or corrupted file cannot leave the session half-loaded.

`WorldStore` (shown in `BunkerMod` above) embeds named child worlds inside the installed parent's `.msav` as a `CustomChunk`:
- `put(key, world)` transfers disposal ownership to the store (duplicate keys or already-registered contexts throw; a world closed elsewhere drops out on the next write). `remove(key)` detaches without closing.
- The `releasePolicy` passed to the constructor handles published worlds on reset, replacement, and close; `Context::closeLater` is usually what you want so teardown waits for a clean host boundary instead of running mid-save or mid-load.
- `WorldStore.current(name)` returns the store owned by the installed world (inherited parent handlers return `null`).
- Every mod loading a save with an embedded `WorldStore` chunk must register that store locally; missing declarations fail loudly instead of silently dropping worlds.

</details>

<details>
<summary><b>Multiplayer and replication (<code>seam.net</code>)</b></summary>

Vanilla networking assumes one active map per connection. On a client connected to a server, `world.update(...)` is rejected by default so a child world cannot interfere with the host packet flow. Set `config.localSimulation = true` for offline client-side worlds (menu previews, local scenes) that send and receive nothing over the host connection.

On a server, outgoing packets from a child world are dropped by default. Wire `config.broadcast` to forward them over your own protocol (the callback runs while the child world is installed):

```java
import mindustry.gen.*;
import seam.core.*;
import seam.net.*;

var arena = new Context(config -> {
    config.broadcast = (packet, reliable, except) -> {
        myNet.sendToRoom("bunker-1", packet, reliable, except);
    };
});

//server: serialize active non-player entities and buildings
byte[] unitData = arena.get(() -> EntitySync.write(unit));
byte[] buildData = arena.get(() -> EntitySync.writeBuilding(build));

//client: apply snapshots and advance interpolation
replica.run(() -> {
    Syncc entity = EntitySync.read(unitData);
    Building building = EntitySync.readBuilding(buildData);
    EntitySync.interpolate();
});

//client: remove replica and retire its ID
replica.run(() -> EntitySync.remove(entityId));
```

- `EntitySync.read` returns `null` for retired IDs and throws if a snapshot overlaps the host player or mismatches class IDs.
- `EntitySync.remove(id)` retires the ID even if removal arrives before the entity's first snapshot, preventing late packets from resurrecting it.
- `EntitySync.writeBuilding` / `readBuilding` match by center tile and return `null` on an empty tile or mismatched block.
- `EntitySync` intentionally ignores `Player` entities; player state belongs to `WorldPlayer` and the host connection.

</details>

<details>
<summary><b>Campaigns (<code>seam.campaign</code>)</b></summary>

By default, child worlds share the host campaign:
- Worlds with `rules.sector == null` (interiors, caves, ships) inherit the host tech tree and campaign settings and persist inside the parent `.msav` via `WorldStore`.
- Distinct sectors (`rules.sector != null`) can run concurrently in the host campaign. Seam isolates their save cursors, steps the shared `Universe` clock once per frame, and skips offline turn production for live sectors. Stepping the exact same sector in two live worlds of the same campaign is rejected.

For a campaign completely separate from the host, attach `CampaignProfile` (isolated `Universe`, sector records, planet rules/positions, and research backed by a `Settings` instance) and `CampaignSaves` (save catalog and preview directory):

```java
import arc.*;
import seam.campaign.*;
import seam.client.*;
import seam.core.*;

var profile = new Settings();

var sectorA = new Context(config -> config.headless = false);
var sectorB = new Context(config -> config.headless = false);

WorldView.attach(sectorA);
WorldView.attach(sectorB);

CampaignProfile.attach(sectorA, profile);
CampaignProfile.share(sectorB, sectorA);

CampaignSaves.attach(sectorA, saveDir);
CampaignSaves.share(sectorB, sectorA);
```

- `CampaignProfile` manages `CampaignResearch` internally, so don't attach research separately on top of it (and detach `CampaignProfile` before detaching `CampaignResearch`).
- `CampaignSaves` is only needed for displayed isolated campaigns. It requires an attached `WorldView` and an initialized host save catalog, auto-attaches `WorldPlayer` if missing, and leaves autosave off unless you pass `true` to the 3-argument overload. Headless isolated campaigns need neither `WorldView` nor `CampaignSaves`.
- Passing `null` as the source (`CampaignProfile.share(world, null)` or `CampaignResearch.share(world, null)`) detaches a world back to the host campaign.
- For an isolated tech tree without a separate campaign, use standalone `CampaignResearch.attach` / `share`. Content definitions (`Block`, `UnitType`, `Planet`, etc.) always stay global.

</details>

<details>
<summary><b>Third-party Java mods (<code>seam.compat</code>)</b></summary>

JSON/HJSON mods and pure-content Java mods (only registering `Block`, `UnitType`, `DrawPart`, `Consume`, `PlanetGenerator`, etc.) work out of the box because content registries stay shared. Conflicts happen when a Java mod stores live world objects (`World`, `GameState`, `Tile`, `Building`, `Entityc`, `EntityGroup`, `QuadTree`, `Rules`, `Teams`, `PowerGraph`, pathfinders, `Logic`) in static fields or singletons, or registers foreign `CustomChunk`s or global `ApplicationListener`s.

Seam calls `Compat.install()` in `Seam#init()`, scanning enabled Java mods that don't depend on Seam and showing a warning dialog if conflicts exist. Unbridged conflicts block child world creation. You can inspect `Compat.conflicts()`, enforce `Compat.check()` in tests, or bridge a foreign mod:

```java
import mindustry.game.EventType.*;
import mindustry.io.*;
import seam.compat.*;

Compat.shareChunk("other-mod-id-map");
Compat.bindField(OtherMod.class, "activeCache", OtherCache::new);
Compat.bindCollection(OtherMod.class, "pendingBuilds");
Compat.shareEvents(otherModLoader, type -> type == WorldLoadEvent.class);

Compat.register("other-mod",
                world -> otherState.own(world, new OtherState()),
world -> SaveVersion.addCustomChunk("other-mod-data", new OtherChunk())
);
```

All `Compat` methods return a `Disposable` handle to unregister the bridge. `Compat.register("other-mod")` also has a 1-argument overload to mark a mod safe without lifecycle hooks. Foreign host `CustomChunk`s and global `ApplicationListener`s are never copied into child worlds automatically.

</details>

## Under the Hood

<details>
<summary><b>How isolation works and current limitations</b></summary>

On every `Context` entry, Seam swaps `Vars.world`, `Vars.state`, `Vars.headless`, `Groups`, `Events.events`, the nine reused mutable native event payloads, entity ID tracking (`Network.EntityIds`), time and RNG (`Time.time`, `Time.timeRaw`, `Time.runs`, `Time.removal`, `Mathf.rand`, `Lightning.lastSeed`, `GlobalVars.rand`), per-world services (`logic`, `spawner`, `indexer`, `pathfinder`, `controlPath`, `fogControl`, `asyncCore`, `unitPhysics`, `avoidance`), and smaller engine tables (`RegenProjector`, `LandingPad`, `LExecutor.unitTimeouts`, `LogicDisplay.displays`, `SaveVersion.customChunks`, nested `SaveFileReader` chunk state, and `Saves` cursors). `Time.delta` and `Graphics.deltaTime` are scoped around `update(float)`, `Vars.logicVars.update()` refreshes on entry, and headless worlds mute `Core.audio.sfxVolume` to `0`.

Because vanilla `Pathfinder`, `ControlPathfinder`, and `FogControl` read global `Vars` from background threads, Seam moves flow-field updates onto a single-world-at-a-time `Seam Worker`, runs control paths and fog on the main thread, and drains pending async and physics work before every switch and teardown.

Content registries (`Vars.content`) stay shared across all worlds, since blocks, units, items, and planets are global singletons in Mindustry. Accessors for private engine fields are generated at build time in `annotations/` behind lazy `Engine` holder classes, so headless servers never eagerly load client-only classes.

**Current limitations:**
- **Map data assets (`DataPatchLoadEvent`):** child worlds throw `IllegalStateException` when loading map patches that bundle asset files (`e.assets.any()`), because Mindustry loads those assets directly into global `Core.atlas` and `Core.assets`.
- **Per-world `ContentPatcher` state:** vanilla `ContentPatcher` mutates fields on shared `Vars.content` singletons in place, and Seam does not yet isolate or swap patcher state per context. Applying stat patches in one world currently affects shared definitions; isolated per-world patcher switching may be added in a future release.

</details>

## Building and Contributing

Requires **JDK 17** and a Git clone. Set `ANDROID_HOME` (or `ANDROID_SDK_ROOT`) with Android platform `android-34` and build-tools `34.0.0` if you want to run `deploy` locally; otherwise GitHub Actions builds `Seam.jar` for you.

| Task | Output / Effect |
| --- | --- |
| `./gradlew jar` | Desktop-only `build/libs/SeamDesktop.jar`. |
| `./gradlew deploy` | Cross-platform desktop + Android `build/libs/Seam.jar`. |
| `./gradlew check` | Verifies the build against the Mindustry version pinned in `gradle.properties`. |
| `./gradlew run` | Builds, installs into your detected client, and launches Mindustry. |
| `./gradlew publishToMavenLocal` | Publishes Seam with sources and Javadoc JARs to `~/.m2`. |

## Credits

- **stabu-dev** - project creator, design, and direction.
- **Gemini 4 Neon** (Google's AI model) - essentially doing all of Seam's coding work.
- **GglLfr** - [MindustryClient](https://github.com/GglLfr/MindustryClient) Gradle plugin.

PRs and bug reports are welcome; check [CONTRIBUTING.md](CONTRIBUTING.md) first (mainly: gameplay belongs in dependent mods, not Seam, and changes must stay Android compatible). Licensed under [GNU GPL-3.0](LICENSE).