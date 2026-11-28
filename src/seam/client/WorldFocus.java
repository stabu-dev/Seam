package seam.client;

import arc.*;
import arc.files.*;
import arc.func.*;
import arc.input.*;
import arc.scene.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import mindustry.*;
import mindustry.core.*;
import mindustry.game.EventType.*;
import mindustry.input.*;
import seam.core.*;

/**
 * Routes Mindustry's native client loop ({@link Control}, {@link Renderer}, {@link UI}) and {@link Core#input}
 * into a focused child {@link Context} while keeping host simulation ({@link Logic} and networking) on the host.
 */
public final class WorldFocus{
    private static final ObjectSet<InputHandler> initializedInputs = new ObjectSet<>();
    private static final ObjectSet<Context> watchedWorlds = new ObjectSet<>();
    private static final Seq<Cons2<Context, Context>> listeners = new Seq<>();
    private static final Seq<Cons<Context>> beforeRenderListeners = new Seq<>();

    /** When true, {@link Control}, {@link UI}, and {@link Core#input} temporarily run on host (for example while the pause menu is open). */
    public static Boolp hostUi = () -> Vars.ui != null && Vars.ui.paused != null && Vars.ui.paused.isShown();

    private static boolean installed;
    private static boolean hasPending;
    private static boolean switching;
    private static @Nullable Context focused;
    private static @Nullable Context pendingTarget;

    private WorldFocus(){}

    /** @return currently focused child world, or null when focused on the host */
    public static @Nullable Context current(){
        Scopes.checkThread();
        return focused;
    }

    /** @return whether {@code world} (null for host) is currently focused */
    public static boolean isFocused(@Nullable Context world){
        Scopes.checkThread();
        return focused == world;
    }

    /** Registers a listener invoked in host scope with {@code (previous, next)} after focus changes. */
    public static Disposable onChange(Cons2<Context, Context> listener){
        Scopes.checkThread();
        if(listener == null) throw new IllegalArgumentException("Listener is required.");
        listeners.add(listener);
        return new Disposable(){
            boolean done;
            @Override public void dispose(){ Scopes.checkThread(); if(!done){ done = true; listeners.remove(listener, true); } }
            @Override public boolean isDisposed(){ Scopes.checkThread(); return done; }
        };
    }

    /**
     * Registers a listener invoked in host scope right before {@link Renderer#update()} runs on the focused child world
     * (after {@link Control#update()} has updated the camera and player for the current frame).
     */
    public static Disposable onBeforeRender(Cons<Context> listener){
        Scopes.checkThread();
        if(listener == null) throw new IllegalArgumentException("Listener is required.");
        beforeRenderListeners.add(listener);
        return new Disposable(){
            boolean done;
            @Override public void dispose(){ Scopes.checkThread(); if(!done){ done = true; beforeRenderListeners.remove(listener, true); } }
            @Override public boolean isDisposed(){ Scopes.checkThread(); return done; }
        };
    }

    /**
     * Switches native client control, rendering, UI, and input to {@code world}, or {@code null} to return to the host.
     * Safe to call from inside a child world: the switch is applied at the immediate host boundary.
     */
    public static void set(@Nullable Context world){
        Scopes.checkThread();
        if(world != null){
            Scopes.checkUsable(world);
            if(Vars.headless || Vars.control == null || Vars.renderer == null || Core.input == null){
                throw new IllegalStateException("WorldFocus requires an initialized client.");
            }
            if(!WorldView.attached(world) || !WorldPlayer.attached(world)){
                throw new IllegalStateException("Focused worlds require both WorldView.attach(world) and WorldPlayer.attach(world).");
            }
        }
        if(Context.current() != null || switching){
            pendingTarget = world;
            hasPending = true;
            return;
        }
        hasPending = false;
        pendingTarget = null;
        applyFocus(world);
    }

    /** Returns client focus to the host world. */
    public static void clear(){
        set(null);
    }

    private static void flushPending(){
        if(!hasPending || switching || Context.current() != null) return;
        Context target = pendingTarget;
        hasPending = false;
        pendingTarget = null;
        if(target != null && !Scopes.isReady(target)) target = null;
        applyFocus(target);
    }

    private static void applyFocus(@Nullable Context next){
        Scopes.checkHost();
        if(next == focused) return;
        if(next != null) ensureInstalled();
        if(next != null && watchedWorlds.add(next)){
            next.onDispose(() -> {
                watchedWorlds.remove(next);
                InputHandler handler = Vars.control == null ? null : Vars.control.input;
                if(handler != null) initializedInputs.remove(handler);
                if(focused == next) clear();
            });
        }
        Context previous = focused;
        switching = true;
        try{
            runIn(previous, WorldFocus::deactivateCurrentInput);
            focused = next;
            runIn(next, WorldFocus::activateCurrentInput);
        }catch(Throwable error){
            //best-effort rollback to host so the client is never left without an active InputHandler
            focused = null;
            try{
                activateCurrentInput();
            }catch(Throwable ignored){}
            throw error;
        }finally{
            switching = false;
        }
        if(!listeners.isEmpty()){
            var snapshot = listeners.copy();
            for(int i = 0; i < snapshot.size; i++){
                snapshot.get(i).get(previous, next);
            }
        }
    }

    private static void ensureInstalled(){
        if(installed) return;
        ApplicationCore appCore = findApplicationCore();
        if(appCore == null) throw new IllegalStateException("Could not locate ApplicationCore in Core.app listeners.");
        ApplicationListener[] modules = Reflect.get(ApplicationCore.class, appCore, "modules");
        if(modules == null) throw new IllegalStateException("ApplicationCore modules array is unavailable.");

        InputHandler hostInput = Vars.control.input;
        if(hostInput != null) initializedInputs.add(hostInput);

        ApplicationListener[] wrapped = new ApplicationListener[modules.length];
        for(int i = 0; i < modules.length; i++){
            ApplicationListener module = modules[i];
            if(module == Vars.control){
                wrapped[i] = new FocusModule(module, ModuleKind.control);
            }else if(module == Vars.renderer){
                wrapped[i] = new FocusModule(module, ModuleKind.renderer);
            }else if(module == Vars.ui){
                wrapped[i] = new FocusModule(module, ModuleKind.ui);
            }else{
                wrapped[i] = module;
            }
        }
        Reflect.set(ApplicationCore.class, appCore, "modules", wrapped);

        InputMultiplexer original = Reflect.get(Input.class, Core.input, "inputMultiplexer");
        if(original != null && !(original instanceof FocusMultiplexer)){
            FocusMultiplexer replacement = new FocusMultiplexer();
            replacement.setProcessors(original.getProcessors());
            Reflect.set(Input.class, Core.input, "inputMultiplexer", replacement);
        }

        Events.on(ResetEvent.class, e -> clear());
        Events.on(StateChangeEvent.class, e -> {
            if(e.to == GameState.State.menu) clear();
        });
        Events.run(Trigger.update, WorldFocus::flushPending);

        installed = true;
    }

    private static @Nullable ApplicationCore findApplicationCore(){
        if(Core.app == null) return null;
        Seq<ApplicationListener> appListeners = Core.app.getListeners();
        for(int i = 0; i < appListeners.size; i++){
            if(appListeners.get(i) instanceof ApplicationCore core) return core;
        }
        return null;
    }

    private static void deactivateCurrentInput(){
        if(Vars.control == null || Vars.control.input == null) return;
        InputHandler input = Vars.control.input;
        input.config.forceHide();
        input.inv.hide();
        input.planConfig.hide();
        input.commandRect = false;
        if(input instanceof DesktopInput desktop){
            desktop.panning = false;
            desktop.deleting = false;
            desktop.shouldShoot = false;
            desktop.mode = PlaceMode.none;
        }
        if(Core.input != null){
            Core.input.removeProcessor(input);
            if(input.detector != null) Core.input.removeProcessor(input.detector);
        }
        if(input.uiGroup != null) input.uiGroup.remove();
        WidgetGroup group = Reflect.get(InputHandler.class, input, "group");
        if(group != null) group.remove();
    }

    private static void activateCurrentInput(){
        if(Vars.control == null || Vars.control.input == null) return;
        InputHandler input = Vars.control.input;
        if(!initializedInputs.contains(input)){
            //first activation builds group/uiGroup/inputTable and registers listeners once
            input.add();
            initializedInputs.add(input);
        }else{
            if(Core.input != null){
                Core.input.getInputProcessors().remove(p -> p instanceof InputHandler);
                if(input.detector == null){
                    input.detector = new GestureDetector(20f, 0.5f, 0.3f, 0.15f, input);
                }
                Core.input.removeProcessor(input.detector);
                Core.input.addProcessor(input.detector);
                Core.input.addProcessor(input);
            }
            if(Core.scene != null){
                if(Core.scene.find("inputTable") instanceof Table inputTable){
                    inputTable.clear();
                    input.buildPlacementUI(inputTable);
                }
                if(Vars.ui != null && Vars.ui.hudGroup != null){
                    if(input.uiGroup != null){
                        input.uiGroup.remove();
                        Vars.ui.hudGroup.addChild(input.uiGroup);
                        input.uiGroup.toBack();
                    }
                    WidgetGroup group = Reflect.get(InputHandler.class, input, "group");
                    if(group != null){
                        group.remove();
                        Element marker = Core.scene.find("overlaymarker");
                        if(marker != null){
                            Vars.ui.hudGroup.addChildBefore(marker, group);
                        }else{
                            Vars.ui.hudGroup.addChild(group);
                        }
                    }
                }
            }
            Reflect.invoke(InputHandler.class, input, "initQuadtrees", new Object[0]);
        }
        if(Vars.ui != null && Vars.ui.hudfrag != null){
            if(Vars.ui.hudfrag.blockfrag != null) Vars.ui.hudfrag.blockfrag.rebuild();
            if(Vars.ui.hudfrag.coreItems != null) Vars.ui.hudfrag.coreItems.resetUsed();
        }
    }

    private static @Nullable Context activeTarget(ModuleKind kind){
        Context target = focused;
        if(target == null) return null;
        if(!Scopes.isReady(target)){
            applyFocus(null);
            return null;
        }
        if(kind != ModuleKind.renderer && hostUi != null && hostUi.get()){
            return null;
        }
        return target;
    }

    private static void runIn(@Nullable Context world, Runnable task){
        if(world == null){
            task.run();
        }else{
            world.run(task);
        }
    }

    private enum ModuleKind{
        control, renderer, ui
    }

    private static final class FocusModule implements ApplicationListener{
        private final ApplicationListener delegate;
        private final ModuleKind kind;

        FocusModule(ApplicationListener delegate, ModuleKind kind){
            this.delegate = delegate;
            this.kind = kind;
        }

        @Override public void init(){ delegate.init(); }
        @Override public void resize(int width, int height){ delegate.resize(width, height); }
        @Override public void pause(){ delegate.pause(); }
        @Override public void resume(){ delegate.resume(); }
        @Override public void dispose(){ delegate.dispose(); }
        @Override public void fileDropped(Fi file){ delegate.fileDropped(file); }

        @Override
        public void update(){
            flushPending();
            Context target = activeTarget(kind);
            try{
                if(target == null){
                    delegate.update();
                }else{
                    if(kind == ModuleKind.renderer && !beforeRenderListeners.isEmpty()){
                        for(int i = 0; i < beforeRenderListeners.size; i++){
                            beforeRenderListeners.get(i).get(target);
                        }
                    }
                    target.run(delegate::update);
                }
            }finally{
                flushPending();
            }
        }
    }

    private static final class FocusMultiplexer extends InputMultiplexer{
        private boolean dispatch(Boolp call){
            Context target = activeTarget(ModuleKind.ui);
            if(target == null) return call.get();
            boolean result;
            try{
                result = target.get(call::get);
            }finally{
                flushPending();
            }
            return result;
        }

        @Override public boolean keyDown(KeyCode keycode){ return dispatch(() -> super.keyDown(keycode)); }
        @Override public boolean keyUp(KeyCode keycode){ return dispatch(() -> super.keyUp(keycode)); }
        @Override public boolean keyTyped(char character){ return dispatch(() -> super.keyTyped(character)); }
        @Override public boolean touchDown(int screenX, int screenY, int pointer, KeyCode button){ return dispatch(() -> super.touchDown(screenX, screenY, pointer, button)); }
        @Override public boolean touchUp(int screenX, int screenY, int pointer, KeyCode button){ return dispatch(() -> super.touchUp(screenX, screenY, pointer, button)); }
        @Override public boolean touchDragged(int screenX, int screenY, int pointer){ return dispatch(() -> super.touchDragged(screenX, screenY, pointer)); }
        @Override public boolean mouseMoved(int screenX, int screenY){ return dispatch(() -> super.mouseMoved(screenX, screenY)); }
        @Override public boolean scrolled(float amountX, float amountY){ return dispatch(() -> super.scrolled(amountX, amountY)); }
    }
}