package com.revc.game;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.view.DisplayCutout;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * On-screen virtual gamepad, drawn directly over the SDL surface.
 *
 * Feeds everything into the native side (TouchControls.cpp) exactly as a
 * real SDL_GameController would -- a left stick, a right stick, and the
 * standard PS2-style face/shoulder/dpad buttons -- using the game's own
 * default bindings (see CControllerConfigManager::MapIdToButtonId() in
 * ControllerConfig.cpp, the actual source of truth this mirrors):
 *   Circle = fire, Cross = accelerate/sprint, Square = brake/jump,
 *   Triangle = enter/exit vehicle, R1 = handbrake/target, L1 = radio/phone,
 *   L2/R2 = cycle weapon or look left/right, Select = change camera,
 *   L3 = horn/duck, D-Pad = frontend navigation.
 *
 * There is no right stick: any finger that lands on empty screen (not on a
 * button, not on the left stick) is a swipe-to-look/aim finger. Its movement
 * is sent as per-frame deltas (nativeAddLook), so the view turns as far as you
 * swipe and stops when you stop.
 *
 * The frontend menu is entirely D-Pad + Cross/Circle + Start driven (no
 * mouse), so the layout adapts to what nativeGetGameContext() reports:
 * menu, on foot, or in a vehicle.
 */
public class TouchControlsView extends View {

    private static native void nativeSetStick(int stick, float x, float y);
    private static native void nativeSetButton(int button, boolean pressed);
    private static native void nativeAddLook(float dx, float dy);
    private static native void nativeSpawnVehicle(int model);
    private static native boolean nativeIsNearVehicle();
    private boolean nearVehicle;
    private static native boolean nativeIsPhoneRinging();
    private boolean phoneRinging;
    private static native boolean nativeIsFireHidden();
    private boolean fireHidden;
    private static native int nativeHintButtons();
    private int hintButtons;
    private Bitmap[] hintArt;

    private static native String nativeHintText();
    private static native boolean nativeIsScoped();
    private String hintText = "";
    private boolean scoped;
    private static native boolean nativeCanSwap();
    private boolean canSwap;
    private final Paint hintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    // Hint box with the button icons right inside the sentence.
    private void drawHintButtons(Canvas canvas) {
        if (hintText.isEmpty() || editMode || currentContext == 0) return;
        if (hintArt == null) {
            int[] ids = {R.drawable.ic_run, R.drawable.ic_veh_car, R.drawable.ic_shoot, R.drawable.ic_jump,
                    R.drawable.ic_aim, R.drawable.ic_accelerate, R.drawable.ic_brake, R.drawable.ic_handbrake,
                    R.drawable.ic_horn, R.drawable.ic_job, R.drawable.ic_shop_buy, R.drawable.ic_shop_exit,
                    R.drawable.ic_swap, R.drawable.ic_phone};
            hintArt = new Bitmap[ids.length];
            for (int i = 0; i < ids.length; i++) hintArt[i] = loadIcon(getContext(), ids[i]);
        }
        java.util.List<String> names = java.util.Arrays.asList(
                "SPRINT", "ENTER", "FIRE", "JUMP", "AIM", "GAS", "BRAKE", "DRIFT", "HORN", "JOB", "SWAP");
        float left = height * 0.065f, top = height * 0.058f, boxW = height * 0.46f;
        float line = height * 0.062f, pad = height * 0.008f;
        hintPaint.setTextSize(height * 0.035f);
        String[] words = hintText.trim().split(" +");
        for (int pass = 0; pass < 2; pass++) { // first measures the box, second draws
            float x = left, y = top;
            for (String word : words) {
                String bare = word.replaceAll("[^A-Z]", "");
                int icon = names.indexOf(bare);
                if (icon == 10) icon = phoneRinging ? 13 : 12; // same key answers the phone
                else if (inShop && icon == 0) icon = 10;
                else if (inShop && icon == 1) icon = 11;
                float w = icon >= 0 ? line : hintPaint.measureText(word);
                if (x + w > left + boxW && x > left) { x = left; y += line; }
                if (pass == 1) {
                    if (icon >= 0) canvas.drawBitmap(hintArt[icon], null, new RectF(x, y, x + line, y + line), iconPaint);
                    else {
                        hintPaint.setColor(0xFFDDDDDD);
                        canvas.drawText(word, x, y + line * 0.68f, hintPaint);
                    }
                }
                x += w + hintPaint.measureText(" ");
            }
            if (pass == 0) {
                hintPaint.setColor(0xB0000000);
                canvas.drawRect(left - pad, top - pad, left + boxW + pad, y + line + pad, hintPaint);
            }
        }
    }

    // Sniper and camera: + and - replace sprint.
    private void layoutScope() {
        float r = height * 0.065f;
        float y = areaBottom - r * 1.6f;
        placeCircle(BTN_CROSS, areaRight - r * 1.6f, y, r);
        placeCircle(BTN_SQUARE, areaRight - r * 4.2f, y, r);
        b(BTN_CROSS).icon = loadIcon(getContext(), R.drawable.ic_zoom_out);
        b(BTN_SQUARE).icon = loadIcon(getContext(), R.drawable.ic_zoom_in);
    }
    private static native int nativeVehicleKind();
    private int vehicleKind;
    private Bitmap[] vehicleArt;
    private static native int nativeWeaponKind();
    private int weaponKind;
    private Bitmap[] weaponArt;
    private long lastSprintTap, lastKnobTap;

    // In model-number order, starting at 130 (MI_LANDSTAL).
    private static final String[] VEHICLES = "LANDSTAL,IDAHO,STINGER,LINERUN,PEREN,SENTINEL,RIO,FIRETRUCK,TRASH,STRETCH,MANANA,INFERNUS,VOODOO,PONY,MULE,CHEETAH,AMBULAN,FBICAR,MOONBEAM,ESPERANT,TAXI,WASHING,BOBCAT,MRWHOOP,BFINJECT,HUNTER,POLICE,ENFORCER,SECURICA,BANSHEE,PREDATOR,BUS,RHINO,BARRACKS,CUBAN,CHOPPER,ANGEL,COACH,CABBIE,STALLION,RUMPO,RCBANDIT,ROMERO,PACKER,SENTXS,ADMIRAL,SQUALO,SEASPAR,PIZZABOY,GANGBUR,AIRTRAIN,DEADDODO,SPEEDER,REEFER,TROPIC,FLATBED,YANKEE,CADDY,ZEBRA,TOPFUN,SKIMMER,PCJ600,FAGGIO,FREEWAY,RCBARON,RCRAIDER,GLENDALE,OCEANIC,SANCHEZ,SPARROW,PATRIOT,LOVEFIST,COASTG,DINGHY,HERMES,SABRE,SABRETUR,PHEONIX,WALTON,REGINA,COMET,DELUXO,BURRITO,SPAND,MARQUIS,BAGGAGE,KAUFMAN,MAVERICK,VCNMAV,RANCHER,FBIRANCH,VIRGO,GREENWOO,JETMAX,HOTRING,SANDKING,BLISTAC,POLMAV,BOXVILLE,BENSON,MESA,RCGOBLIN,HOTRINA,HOTRINB,BLOODRA,BLOODRB,VICECHEE".split(",");

    private static final String[][] CHEATS = {
        {"Weapons 1", "THUGSTOOLS"}, {"Weapons 2", "PROFESSIONALTOOLS"}, {"Weapons 3", "NUTTERTOOLS"},
        {"Full health", "ASPIRINE"}, {"Armour", "PRECIOUSPROTECTION"},
        {"Clear wanted level", "LEAVEMEALONE"}, {"Raise wanted level", "YOUWONTTAKEMEALIVE"},
        {"Sunny", "ALOVELYDAY"}, {"Rain", "CATSANDDOGS"}, {"Fog", "CANTSEEATHING"},
        {"Fast game", "ONSPEED"}, {"Slow motion", "BOOOOOORING"},
        {"Flying cars", "COMEFLYWITHME"}, {"Cars drive on water", "SEAWAYS"}, {"Blow up cars", "BIGBANG"},
    };

    private void showList(String title, String[] items, android.content.DialogInterface.OnClickListener pick) {
        new AlertDialog.Builder(getContext()).setTitle(title).setItems(items, pick)
                .setNegativeButton("CLOSE", null).show();
    }

    private void showCheatMenu() {
        showList("Menu", new String[]{"Spawn vehicle", "Cheats", "Type a code"}, (d, which) -> {
            if (which == 0) {
                java.util.List<String> names = new java.util.ArrayList<>();
                final java.util.List<Integer> models = new java.util.ArrayList<>();
                for (int i = 0; i < VEHICLES.length; i++) {
                    String v = VEHICLES[i];
                    if (v.startsWith("RC") || v.equals("AIRTRAIN") || v.equals("DEADDODO") || v.equals("CHOPPER")) continue;
                    names.add(v);
                    models.add(130 + i);
                }
                showList("Spawn vehicle", names.toArray(new String[0]),
                        (d2, n) -> nativeSpawnVehicle(models.get(n)));
            } else if (which == 1) {
                String[] labels = new String[CHEATS.length];
                for (int i = 0; i < CHEATS.length; i++) labels[i] = CHEATS[i][0];
                showList("Cheats", labels, (d2, n) -> {
                    for (char ch : CHEATS[n][1].toCharArray()) nativeCheatChar(ch);
                });
            } else {
                showCheatDialog();
            }
        });
    }

    private static native void nativeCheatChar(int c);
    private static native void nativeSetMenuMouse(float x, float y, boolean down);
    private static native void nativeSkipCutscene();
    private static native int nativeGetGameContext(); // 0 = menu, 1 = on foot, 2 = in vehicle, 3 = cutscene, 4 = in a helicopter
    private static native boolean nativeIsControllerConnected();
    private static native void nativeSetRenderScale(int percent);
    private static native int nativeGetRenderScale();

    private static final int STICK_LEFT = 0;
    private static final int STICK_RIGHT = 1;

    private static final int BTN_CIRCLE = 0;
    private static final int BTN_CROSS = 1;
    private static final int BTN_SQUARE = 2;
    private static final int BTN_TRIANGLE = 3;
    private static final int BTN_L1 = 4;
    private static final int BTN_R1 = 5;
    private static final int BTN_L2 = 6;
    private static final int BTN_R2 = 7;
    private static final int BTN_SELECT = 8;
    private static final int BTN_START = 9;
    private static final int BTN_L3 = 10;
    private static final int BTN_R3 = 11;
    private static final int BTN_DPAD_UP = 12;
    private static final int BTN_DPAD_DOWN = 13;
    private static final int BTN_DPAD_LEFT = 14;
    private static final int BTN_DPAD_RIGHT = 15;
    // UI-only: opens the on-screen keyboard to type cheat codes. Never sent to
    // the game as a pad button (see setPressed/handleUp).
    private static final int BTN_KEYBOARD = 16;
    // UI-only steering arrows for cars. They drive the left stick's X axis
    // (see updateSteering) and are never sent to the game as pad buttons.
    private static final int BTN_STEER_LEFT = 17;
    private static final int BTN_STEER_RIGHT = 18;

    private static final int CONTEXT_MENU = 0;
    private static final int CONTEXT_ON_FOOT = 1;
    private static final int CONTEXT_VEHICLE = 2;
    private static final int CONTEXT_CUTSCENE = 3;
    // In a helicopter: like CONTEXT_VEHICLE, but flown with the analog stick
    // instead of the steering arrows.
    private static final int CONTEXT_HELICOPTER = 4;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    // Swipe-to-look tuning. A finger movement is converted to a fraction of
    // the screen's short side and multiplied by this, giving "mouse counts"
    // that the game treats like real mouse movement (so the in-game mouse
    // sensitivity slider scales it too). At the game's default sensitivity
    // 500 is roughly half a turn (~180 degrees) for a swipe the height of the
    // screen. Raise for a faster camera, lower for a slower/more precise one.
    private static final float LOOK_SENSITIVITY = 500f;

    // On foot, the game's vertical mouse gain is ~2x its horizontal one, which
    // makes up/down feel twice as touchy as left/right for the same swipe
    // distance. This evens them out. 1.0 = the game's raw ratio.
    private static final float LOOK_VERTICAL_SCALE = 0.55f;

    // On foot the game's mouse input treats "mouse down" as "look up", which is
    // the opposite of what a swipe should do. true = swipe up looks up, swipe
    // down looks down. Set to false if you prefer flight-stick style.
    private static final boolean LOOK_SWIPE_UP_LOOKS_UP = true;

    // While aiming (APUNTAR/R1 or DISPARAR/fire held, on foot) the camera slows
    // down by this factor for fine adjustments. 1.0 = no slowdown.
    private static final float AIM_SENSITIVITY_SCALE = 0.7f;

    // The finger currently swiping to look/aim, and where it was last seen.
    private int lookPointerId = -1;
    private float lookLastX, lookLastY;

    private static final class Stick {
        final int id;
        final String prefKey; // "L" / "R" -- stable identity for saved layout customization
        float baseRadius;
        float knobRadius;
        PointF center = new PointF();
        PointF knob = new PointF();
        int pointerId = -1;
        boolean visible = true;

        Stick(int id, String prefKey) {
            this.id = id;
            this.prefKey = prefKey;
        }
    }

    private static final class Button {
        final int id;
        String label;
        Bitmap icon; // when set, drawn instead of the plain circle+label (see onDraw)
        RectF hitRect = new RectF();
        boolean roundedRect = false; // vs circle
        int pointerId = -1;
        boolean pressed = false;
        boolean visible = true;

        Button(int id, String label) {
            this.id = id;
            this.label = label;
        }
    }

    private final Stick leftStick = new Stick(STICK_LEFT, "L");
    // No longer a visible/touchable joystick: kept only as a layout anchor so
    // the face buttons (which are positioned relative to where the right stick
    // used to be) stay exactly where they were.
    private final Stick rightStick = new Stick(STICK_RIGHT, "R");

    // A finger that landed on empty menu space (not on the D-Pad/OK/Atras/
    // Start) acts as a direct pointer: menus support real mouse hover/click
    // already, this just feeds it. Independent of the D-Pad, both work at
    // the same time.
    private int menuMousePointerId = -1;

    private final Button[] buttons = new Button[]{
            new Button(BTN_CIRCLE, "O"),
            new Button(BTN_CROSS, "X"),
            new Button(BTN_SQUARE, "□"), // square
            new Button(BTN_TRIANGLE, "△"), // triangle
            new Button(BTN_L1, "L1"),
            new Button(BTN_R1, "R1"),
            new Button(BTN_L2, "L2"),
            new Button(BTN_R2, "R2"),
            new Button(BTN_SELECT, "SELECT"),
            new Button(BTN_START, "START"),
            new Button(BTN_L3, "L3"),
            new Button(BTN_R3, "R3"),
            new Button(BTN_DPAD_UP, "↑"),
            new Button(BTN_DPAD_DOWN, "↓"),
            new Button(BTN_DPAD_LEFT, "←"),
            new Button(BTN_DPAD_RIGHT, "→"),
            new Button(BTN_KEYBOARD, "KEY"),
            new Button(BTN_STEER_LEFT, "◀"),
            new Button(BTN_STEER_RIGHT, "▶"),
    };

    private int width, height;
    private int currentContext = CONTEXT_ON_FOOT;
    private float baseLabelSize;

    // Punch-hole/notch safe area, in sensorLandscape this can land on either
    // the left or right edge depending on which way the phone is rotated --
    // controls need to steer clear of it or a real camera cutout eats them.
    private int safeLeft, safeTop, safeRight, safeBottom;

    // Usable area after the safe insets above -- every layout*() method
    // anchors to these instead of raw 0/width/height.
    private float areaLeft, areaTop, areaRight, areaBottom;

    // Per-control, per-context position offset and size scale, so a control
    // dragged/resized in the on-foot layout doesn't affect the vehicle one
    // (they mostly share the same button IDs but different default spots).
    private final SharedPreferences layoutPrefs;
    private boolean editMode = false;
    private Button selectedButton;
    private Stick selectedStick;
    private final RectF editToggleRect = new RectF();
    private final RectF shrinkRect = new RectF();
    private final RectF growRect = new RectF();
    private final RectF resetRect = new RectF();
    private static final float MIN_SCALE = 0.5f;
    private static final float MAX_SCALE = 1.8f;

    // Internal render resolution (see DEVICE{GET,SET}RENDERSCALE, wired up
    // through librw's GL3/SDL2 backend): a performance/sharpness tradeoff,
    // independent of everything else here. 100 = native. Persisted globally
    // (not per-context like the layout customization above).
    //
    // UI disabled for now: on-device testing showed visible flicker when
    // changing it (still not root-caused -- possibly MIUI's Game Turbo
    // overlay fighting for the same top-right corner, possibly something
    // in our own blit path; needs to be reproduced without that overlay in
    // the way before it's trusted). The native engine plumbing stays in
    // (dead code, only reachable from here) so it doesn't need re-doing
    // once it's actually root-caused -- just flip this back to true.
    private static final boolean RENDER_SCALE_UI_ENABLED = false;
    private static final String PREF_RENDER_SCALE = "render_scale_percent";
    private static final int RENDER_SCALE_MIN = 25;
    private static final int RENDER_SCALE_MAX = 100;
    private static final int RENDER_SCALE_STEP = 5;
    private int renderScalePercent;
    // The native engine may still be mid-init when this view first attaches
    // (it runs on its own thread) -- nativeSetRenderScale() itself is safe
    // to call any time (see Engine::setRenderScale's own guard), so we just
    // keep re-applying the saved value on every poll tick until it reads
    // back correctly, then stop.
    private boolean renderScaleApplied = false;
    private boolean showRenderScalePanel = false;
    private final RectF renderScaleBadgeRect = new RectF();
    private final RectF renderScaleCloseRect = new RectF();
    private final RectF renderScalePlusRect = new RectF();
    private final RectF renderScaleMinusRect = new RectF();

    private final Handler contextPoller = new Handler(Looper.getMainLooper());
    private final Runnable pollContext = new Runnable() {
        @Override
        public void run() {
            int ctx;
            boolean controllerConnected;
            try {
                ctx = nativeGetGameContext();
                controllerConnected = nativeIsControllerConnected();
                boolean ringing = nativeIsPhoneRinging();
                if (ringing != phoneRinging) {
                    phoneRinging = ringing;
                    invalidate();
                }
                boolean hide = nativeIsFireHidden();
                if (hide != fireHidden) {
                    fireHidden = hide;
                    invalidate();
                }
                int kind = nativeWeaponKind();
                if (kind != weaponKind) {
                    weaponKind = kind;
                    invalidate();
                }
                boolean shop = nativeIsInShop();
                if (shop != inShop) {
                    inShop = shop;
                    layoutControls();
                    invalidate();
                }
                int vk = nativeVehicleKind();
                if (vk != vehicleKind) {
                    vehicleKind = vk;
                    invalidate();
                }
                String text = nativeHintText();
                if (!text.equals(hintText)) {
                    hintText = text;
                    invalidate();
                }
                boolean swap = nativeCanSwap();
                if (swap != canSwap) {
                    canSwap = swap;
                    layoutControls();
                    invalidate();
                }
                boolean zoom = nativeIsScoped();
                if (zoom != scoped) {
                    scoped = zoom;
                    layoutControls();
                    invalidate();
                }
                int hints = nativeHintButtons();
                if (hints != hintButtons) {
                    hintButtons = hints;
                    invalidate();
                }
                boolean near = nativeIsNearVehicle();
                if (near != nearVehicle) {
                    nearVehicle = near;
                    invalidate();
                }
                if (RENDER_SCALE_UI_ENABLED && !renderScaleApplied) {
                    nativeSetRenderScale(renderScalePercent);
                    if (nativeGetRenderScale() == renderScalePercent) renderScaleApplied = true;
                }
            } catch (UnsatisfiedLinkError e) {
                ctx = currentContext; // native lib not ready yet, keep current layout
                controllerConnected = false;
            }

            // A real gamepad drives pad 0 directly the moment it's connected
            // (see CapturePad() in sdl2.cpp) -- the virtual controls would
            // just be redundant clutter on screen, or worse, fight the
            // physical stick if a finger is still resting on one.
            boolean shouldShow = !controllerConnected;
            if (shouldShow != (getVisibility() == VISIBLE)) {
                if (!shouldShow) {
                    releaseAllInput();
                    editMode = false;
                    selectedButton = null;
                    selectedStick = null;
                }
                setVisibility(shouldShow ? VISIBLE : GONE);
            }

            if (ctx != currentContext) {
                currentContext = ctx;
                releaseAllInput();
                layoutControls();
                invalidate();
            }
            contextPoller.postDelayed(this, 200);
        }
    };

    // Custom artwork for the buttons that used to just show a Spanish word --
    // each one is a complete button graphic (its own glossy circle/bezel),
    // so it's drawn in place of our usual fillPaint+strokePaint circle and
    // label, not on top of it (see onDraw). Loaded once here; buttons.icon
    // just points at whichever of these applies for the current context.
    private final Bitmap icRun, icJump, icShoot, icEnterVehicle, icExitVehicle,
            icPhone, icAim, icCamera, icAccelerate, icBrake, icHandbrake, icRadio, icHorn, icKeyboard, icSteerLeft, icSteerRight, icPause, icCrouch, icLookBack, icJob;

    private Bitmap loadIcon(Context context, int resId) {
        return BitmapFactory.decodeResource(context.getResources(), resId);
    }

    public TouchControlsView(Context context) {
        super(context);
        setWillNotDraw(false);

        icRun = loadIcon(context, R.drawable.ic_run);
        icJump = loadIcon(context, R.drawable.ic_jump);
        icShoot = loadIcon(context, R.drawable.ic_shoot);
        icEnterVehicle = loadIcon(context, R.drawable.ic_enter_vehicle);
        icExitVehicle = loadIcon(context, R.drawable.ic_exit_vehicle);
        icPhone = loadIcon(context, R.drawable.ic_phone);
        icAim = loadIcon(context, R.drawable.ic_aim);
        icCamera = loadIcon(context, R.drawable.ic_camera);
        icKeyboard = loadIcon(context, R.drawable.ic_keyboard);
        icSteerLeft = loadIcon(context, R.drawable.ic_steer_left);
        icSteerRight = loadIcon(context, R.drawable.ic_steer_right);
        icAccelerate = loadIcon(context, R.drawable.ic_accelerate);
        icBrake = loadIcon(context, R.drawable.ic_brake);
        icHandbrake = loadIcon(context, R.drawable.ic_handbrake);
        icRadio = loadIcon(context, R.drawable.ic_radio);
        icHorn = loadIcon(context, R.drawable.ic_horn);
        icPause = loadIcon(context, R.drawable.ic_pause);
        icCrouch = loadIcon(context, R.drawable.ic_crouch);
        icLookBack = loadIcon(context, R.drawable.ic_lookback);
        icJob = loadIcon(context, R.drawable.ic_job);

        layoutPrefs = context.getSharedPreferences("touch_controls_layout", Context.MODE_PRIVATE);
        renderScalePercent = RENDER_SCALE_UI_ENABLED ? layoutPrefs.getInt(PREF_RENDER_SCALE, RENDER_SCALE_MAX) : RENDER_SCALE_MAX;

        fillPaint.setColor(Color.WHITE);
        strokePaint.setColor(Color.WHITE);
        strokePaint.setAlpha(160);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(3f);
        labelPaint.setColor(Color.WHITE);
        labelPaint.setTextAlign(Paint.Align.CENTER);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            setOnApplyWindowInsetsListener((v, insets) -> {
                applyCutoutInsets(insets);
                return insets;
            });
        }
    }

    private void applyCutoutInsets(WindowInsets insets) {
        DisplayCutout cutout = insets.getDisplayCutout();
        int left = 0, top = 0, right = 0, bottom = 0;
        if (cutout != null) {
            left = cutout.getSafeInsetLeft();
            top = cutout.getSafeInsetTop();
            right = cutout.getSafeInsetRight();
            bottom = cutout.getSafeInsetBottom();
        }
        if (left != safeLeft || top != safeTop || right != safeRight || bottom != safeBottom) {
            safeLeft = left;
            safeTop = top;
            safeRight = right;
            safeBottom = bottom;
            layoutControls();
            invalidate();
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        contextPoller.postDelayed(pollContext, 500);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowInsets insets = getRootWindowInsets();
            if (insets != null) applyCutoutInsets(insets);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        contextPoller.removeCallbacks(pollContext);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        width = w;
        height = h;
        layoutControls();
    }

    private Button b(int id) {
        for (Button btn : buttons) if (btn.id == id) return btn;
        return null;
    }

    private void layoutControls() {
        if (width == 0 || height == 0) return;

        areaLeft = safeLeft;
        areaTop = safeTop;
        areaRight = width - safeRight;
        areaBottom = height - safeBottom;

        float margin = Math.min(width, height) * 0.06f;
        float baseRadius = Math.min(width, height) * 0.15f;

        leftStick.baseRadius = baseRadius;
        leftStick.knobRadius = baseRadius * 0.45f;
        leftStick.center.set(areaLeft + margin + baseRadius, areaBottom - margin - baseRadius);
        applyStickCustomization(leftStick);

        rightStick.baseRadius = baseRadius;
        rightStick.knobRadius = baseRadius * 0.45f;
        rightStick.center.set(areaRight - margin - baseRadius, areaBottom - margin - baseRadius);
        applyStickCustomization(rightStick);
        baseLabelSize = baseRadius * 0.3f;
        labelPaint.setTextSize(baseLabelSize);

        for (Button btn : buttons) {
            btn.visible = false;
            btn.roundedRect = false;
            btn.icon = null; // each context re-sets whichever buttons it wants iconified
        }

        switch (currentContext) {
            case CONTEXT_MENU:
                layoutMenu(margin, baseRadius);
                break;
            case CONTEXT_VEHICLE:
                layoutVehicle(margin, baseRadius, false);
                break;
            case CONTEXT_HELICOPTER:
                layoutVehicle(margin, baseRadius, true);
                break;
            case CONTEXT_CUTSCENE:
                layoutCutscene();
                break;
            case CONTEXT_ON_FOOT:
            default:
                layoutOnFoot(margin, baseRadius);
                break;
        }

        if (inShop && currentContext == CONTEXT_ON_FOOT) layoutShop();

        if (scoped && currentContext == CONTEXT_ON_FOOT) layoutScope();

        // Weapon swap: the phone's button (L1), moved next to the action buttons.
        if (canSwap && currentContext == CONTEXT_ON_FOOT) {
            placeCircle(BTN_L1, areaRight - height * 0.33f, areaBottom - height * 0.51f, height * 0.07f);
            b(BTN_L1).icon = loadIcon(getContext(), R.drawable.ic_swap);
        }

        layoutEditToolbar(baseRadius);
        layoutRenderScalePanel(baseRadius);
    }

    /** Small badge, top-right, in every context -- tap to reveal +/- steppers. */
    private void layoutRenderScalePanel(float baseRadius) {
        if (!RENDER_SCALE_UI_ENABLED) return;
        float h = baseRadius * 0.32f;
        float badgeW = baseRadius * 0.6f;
        float right = areaRight - 6f;
        float y = areaTop + 6f;
        renderScaleBadgeRect.set(right - badgeW, y, right, y + h);

        if (!showRenderScalePanel) return;

        float gap = h * 0.25f;
        float sideW = h * 1.3f;
        renderScaleCloseRect.set(renderScaleBadgeRect.left - gap - sideW, y, renderScaleBadgeRect.left - gap, y + h);
        renderScalePlusRect.set(renderScaleCloseRect.left - gap - sideW, y, renderScaleCloseRect.left - gap, y + h);
        renderScaleMinusRect.set(renderScalePlusRect.left - gap - sideW, y, renderScalePlusRect.left - gap, y + h);
    }

    /** Small always-on-top toolbar, bottom-center -- clear of every context's own controls. */
    private void layoutEditToolbar(float baseRadius) {
        float midX = (areaLeft + areaRight) / 2f;
        float toggleH = baseRadius * 0.4f;
        float toggleW = baseRadius * (editMode ? 0.75f : 0.55f);
        float y = areaBottom - toggleH - 6f;
        editToggleRect.set(midX - toggleW / 2f, y, midX + toggleW / 2f, y + toggleH);

        if (editMode) {
            float gap = toggleW * 0.35f;
            float sideW = toggleH * 1.3f;
            shrinkRect.set(editToggleRect.left - gap - sideW, y, editToggleRect.left - gap, y + toggleH);
            growRect.set(editToggleRect.right + gap, y, editToggleRect.right + gap + sideW, y + toggleH);
            resetRect.set(growRect.right + gap, y, growRect.right + gap + sideW * 1.6f, y + toggleH);
        }
    }

    /** Cutscenes take control away entirely -- just one big, unmistakable skip button. */
    private static native boolean nativeIsInShop();
    private boolean inShop;

    // Weapon shop: only browse left/right, buy and exit.
    private void layoutShop() {
        leftStick.visible = false;
        rightStick.visible = false;
        for (Button btn : buttons) btn.visible = false;
        float r = height * 0.09f;
        float y = areaBottom - r * 1.5f;
        int[] ids = {BTN_DPAD_LEFT, BTN_DPAD_RIGHT, BTN_CROSS, BTN_TRIANGLE};
        float[] xs = {areaLeft + r * 1.5f, areaLeft + r * 4f, areaRight - r * 1.5f, areaRight - r * 4f};
        int[] art = {R.drawable.ic_shop_prev, R.drawable.ic_shop_next, R.drawable.ic_shop_buy, R.drawable.ic_shop_exit};
        for (int i = 0; i < ids.length; i++) {
            placeCircle(ids[i], xs[i], y, r);
            b(ids[i]).icon = loadIcon(getContext(), art[i]);
        }
    }

    private void layoutCutscene() {
        leftStick.visible = false;
        rightStick.visible = false;

        float w = width * 0.2f;
        float h = height * 0.09f;
        placeRect(BTN_CROSS, areaRight - w - width * 0.04f, areaBottom - h - height * 0.05f, areaRight - width * 0.04f, areaBottom - height * 0.05f);
        b(BTN_CROSS).label = "JUMP";
        // Skip: round arrow button, bottom right, in the same art as the rest.
        float skipR = height * 0.075f;
        placeCircle(BTN_CROSS, areaRight - skipR * 1.6f, areaBottom - skipR * 1.5f, skipR);
        if (skipArt == null) skipArt = loadIcon(getContext(), R.drawable.ic_skip);
        b(BTN_CROSS).icon = skipArt;
    }

    /** Frontend menus are D-Pad + confirm/cancel + Start driven -- no mouse, no sticks. */
    private Bitmap[] menuArt;
    private Bitmap skipArt;

    private void layoutMenu(float margin, float baseRadius) {
        leftStick.visible = false;
        rightStick.visible = false;

        // D-Pad cross, bottom-left. In a "+" layout the diagonal neighbors
        // (e.g. UP and LEFT) are the tight fit, not the opposite pair (UP and
        // DOWN) -- their center distance is spread*sqrt(2), so spread needs
        // to clear dR*sqrt(2) (~1.41*dR) for the circles not to overlap.
        float dCx = areaLeft + margin + baseRadius * 1.1f;
        float dCy = areaBottom - margin - baseRadius * 1.1f;
        float dR = baseRadius * 0.36f;
        float spread = dR * 1.75f;
        placeCircle(BTN_DPAD_UP, dCx, dCy - spread, dR);
        placeCircle(BTN_DPAD_DOWN, dCx, dCy + spread, dR);
        placeCircle(BTN_DPAD_LEFT, dCx - spread, dCy, dR);
        placeCircle(BTN_DPAD_RIGHT, dCx + spread, dCy, dR);

        // Confirm / cancel, bottom-right. Cancel is Triangle here, not
        // Circle: this game binds "back" to Triangle (TRIANGLE_BACK_BUTTON
        // in config.h), a Circle press does nothing in the frontend.
        float fCx = areaRight - margin - baseRadius;
        float fCy = areaBottom - margin - baseRadius;
        placeCircle(BTN_CROSS, fCx, fCy + dR * 1.9f, dR * 1.3f);
        placeCircle(BTN_TRIANGLE, fCx, fCy - dR * 1.9f, dR * 1.3f);

        float midX = (areaLeft + areaRight) / 2f;
        placeRect(BTN_START, midX - baseRadius * 0.6f, areaTop + margin, midX + baseRadius * 0.6f, areaTop + margin + baseRadius * 0.5f);

        b(BTN_CROSS).label = "OK";
        b(BTN_TRIANGLE).label = "BACK";
        placeCircle(BTN_START, midX, areaTop + margin + baseRadius * 0.35f, baseRadius * 0.4f);
        int[] ids = {BTN_DPAD_UP, BTN_DPAD_DOWN, BTN_DPAD_LEFT, BTN_DPAD_RIGHT, BTN_CROSS, BTN_TRIANGLE, BTN_START};
        int[] art = {R.drawable.ic_menu_up, R.drawable.ic_menu_down, R.drawable.ic_menu_left,
                R.drawable.ic_menu_right, R.drawable.ic_menu_ok, R.drawable.ic_lookback, R.drawable.ic_menu_start};
        if (menuArt == null) {
            menuArt = new Bitmap[art.length];
            for (int i = 0; i < art.length; i++) menuArt[i] = loadIcon(getContext(), art[i]);
        }
        for (int i = 0; i < ids.length; i++) b(ids[i]).icon = menuArt[i];
    }

    // Position from the bottom-right corner, all in units of baseRadius.
    private void corner(int id, Bitmap icon, float dx, float dy, float r, float margin, float unit) {
        placeCircle(id, areaRight - margin - dx * unit, areaBottom - margin - dy * unit, r * unit);
        b(id).icon = icon;
    }

    // Top row: x is a fraction of the screen width.
    private void top(int id, Bitmap icon, float x, float margin, float unit) {
        float r = unit * 0.33f;
        placeCircle(id, areaLeft + (areaRight - areaLeft) * x, areaTop + margin + r, r);
        b(id).icon = icon;
    }

    private void layoutOnFoot(float margin, float u) {
        leftStick.visible = true;
        rightStick.visible = false; // swipe anywhere to look

        corner(BTN_CROSS, icRun, 0.45f, 0.45f, 0.45f, margin, u);
        corner(BTN_CIRCLE, icShoot, 0.45f, 1.75f, 0.50f, margin, u);
        corner(BTN_SQUARE, icJump, 1.75f, 0.45f, 0.42f, margin, u);
        corner(BTN_R1, icAim, 1.80f, 1.70f, 0.42f, margin, u);
        corner(BTN_TRIANGLE, icEnterVehicle, 0.45f, 3.05f, 0.42f, margin, u);

        placeCircle(BTN_L3, leftStick.center.x, leftStick.center.y - u * 1.65f, u * 0.36f);
        b(BTN_L3).icon = icCrouch;

        top(BTN_SELECT, icCamera, 0.25f, margin, u);
        top(BTN_KEYBOARD, icKeyboard, 0.35f, margin, u);
        top(BTN_L1, icPhone, 0.45f, margin, u);
        top(BTN_R3, icLookBack, 0.55f, margin, u);
        top(BTN_START, icPause, 0.65f, margin, u);

        if (BuildConfig.IS_LONG_NIGHT_EDITION) {
            top(BTN_DPAD_LEFT, null, 0.30f, margin + u, u);
            top(BTN_DPAD_RIGHT, null, 0.40f, margin + u, u);
        }
    }

    private void layoutVehicle(float margin, float u, boolean helicopter) {
        leftStick.visible = helicopter || !VEHICLE_STEER_ARROWS;
        rightStick.visible = false;

        corner(BTN_CROSS, icAccelerate, 0.55f, 0.55f, 0.55f, margin, u);
        corner(BTN_SQUARE, icBrake, 1.95f, 0.55f, 0.55f, margin, u);
        corner(BTN_TRIANGLE, icExitVehicle, 0.45f, 1.95f, 0.42f, margin, u);
        corner(BTN_R1, icHandbrake, 1.70f, 1.95f, 0.42f, margin, u);
        corner(BTN_CIRCLE, icShoot, 0.45f, 3.20f, 0.42f, margin, u);
        corner(BTN_L3, icHorn, 1.70f, 3.20f, 0.40f, margin, u);
        corner(BTN_L1, icRadio, 0.45f, 4.40f, 0.40f, margin, u);

        float arrowR = u * 0.62f;
        float firstX = areaLeft + margin * 0.6f + arrowR;
        if (VEHICLE_STEER_ARROWS && !helicopter) {
            placeCircle(BTN_STEER_LEFT, firstX, leftStick.center.y, arrowR);
            b(BTN_STEER_LEFT).icon = icSteerLeft;
            placeCircle(BTN_STEER_RIGHT, firstX + arrowR * 2.4f, leftStick.center.y, arrowR);
            b(BTN_STEER_RIGHT).icon = icSteerRight;
        }
        placeCircle(BTN_L2, firstX, leftStick.center.y - u * 1.6f, u * 0.42f);
        b(BTN_L2).icon = loadIcon(getContext(), R.drawable.ic_fire_left);
        placeCircle(BTN_R2, firstX + arrowR * 2.4f, leftStick.center.y - u * 1.6f, u * 0.42f);
        b(BTN_R2).icon = loadIcon(getContext(), R.drawable.ic_fire_right);

        top(BTN_SELECT, icCamera, 0.25f, margin, u);
        top(BTN_KEYBOARD, icKeyboard, 0.35f, margin, u);
        top(BTN_R3, icJob, 0.55f, margin, u);
        top(BTN_START, icPause, 0.65f, margin, u);
    }

    private void placeCircle(int id, float cx, float cy, float radius) {
        Button btn = b(id);
        btn.visible = true;
        btn.roundedRect = false;
        btn.hitRect.set(cx - radius, cy - radius, cx + radius, cy + radius);
        applyButtonCustomization(btn);
    }

    private void placeRect(int id, float left, float top, float right, float bottom) {
        Button btn = b(id);
        btn.visible = true;
        btn.roundedRect = true;
        btn.hitRect.set(left, top, right, bottom);
        applyButtonCustomization(btn);
    }

    // --- Layout customization (edit mode) ------------------------------------

    private String prefKeyBase(String controlKey) {
        return currentContext + "_" + controlKey;
    }

    private void applyButtonCustomization(Button btn) {
        String key = prefKeyBase("btn" + btn.id);
        float dx = layoutPrefs.getFloat(key + "_dx", 0f);
        float dy = layoutPrefs.getFloat(key + "_dy", 0f);
        float scale = layoutPrefs.getFloat(key + "_scale", 1f);
        if (dx == 0f && dy == 0f && scale == 1f) return;

        float cx = btn.hitRect.centerX() + dx;
        float cy = btn.hitRect.centerY() + dy;
        float w = btn.hitRect.width() * scale;
        float h = btn.hitRect.height() * scale;
        btn.hitRect.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f);
    }

    private void applyStickCustomization(Stick s) {
        String key = prefKeyBase("stick" + s.prefKey);
        float dx = layoutPrefs.getFloat(key + "_dx", 0f);
        float dy = layoutPrefs.getFloat(key + "_dy", 0f);
        float scale = layoutPrefs.getFloat(key + "_scale", 1f);
        s.center.offset(dx, dy);
        s.baseRadius *= scale;
        s.knobRadius *= scale;
        s.knob.set(s.center.x, s.center.y);
    }

    private void saveButtonOffset(Button btn, float dx, float dy) {
        String key = prefKeyBase("btn" + btn.id);
        float prevDx = layoutPrefs.getFloat(key + "_dx", 0f);
        float prevDy = layoutPrefs.getFloat(key + "_dy", 0f);
        layoutPrefs.edit().putFloat(key + "_dx", prevDx + dx).putFloat(key + "_dy", prevDy + dy).apply();
    }

    private void saveStickOffset(Stick s, float dx, float dy) {
        String key = prefKeyBase("stick" + s.prefKey);
        float prevDx = layoutPrefs.getFloat(key + "_dx", 0f);
        float prevDy = layoutPrefs.getFloat(key + "_dy", 0f);
        layoutPrefs.edit().putFloat(key + "_dx", prevDx + dx).putFloat(key + "_dy", prevDy + dy).apply();
    }

    private void adjustSelectedScale(float delta) {
        if (selectedButton != null) {
            String key = prefKeyBase("btn" + selectedButton.id);
            float scale = clampScale(layoutPrefs.getFloat(key + "_scale", 1f) + delta);
            layoutPrefs.edit().putFloat(key + "_scale", scale).apply();
        } else if (selectedStick != null) {
            String key = prefKeyBase("stick" + selectedStick.prefKey);
            float scale = clampScale(layoutPrefs.getFloat(key + "_scale", 1f) + delta);
            layoutPrefs.edit().putFloat(key + "_scale", scale).apply();
        } else {
            return;
        }
        layoutControls();
        invalidate();
    }

    private float clampScale(float scale) {
        return Math.max(MIN_SCALE, Math.min(MAX_SCALE, scale));
    }

    private void resetCurrentContextLayout() {
        SharedPreferences.Editor editor = layoutPrefs.edit();
        String prefix = currentContext + "_";
        for (String k : layoutPrefs.getAll().keySet()) {
            if (k.startsWith(prefix)) editor.remove(k);
        }
        editor.apply();
        selectedButton = null;
        selectedStick = null;
        layoutControls();
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        // Enter button only shows next to a vehicle (always in the layout editor).
        if (!inShop && currentContext == CONTEXT_ON_FOOT) b(BTN_TRIANGLE).visible = editMode || nearVehicle;
        if (!inShop && currentContext == CONTEXT_ON_FOOT) b(BTN_L1).visible = editMode || phoneRinging || canSwap;
        if (currentContext == 2 || currentContext == 4) b(BTN_CIRCLE).visible = editMode || !fireHidden;
        if (!inShop && currentContext == CONTEXT_ON_FOOT) {
            // Jump and crouch are double taps now (sprint button, joystick knob).
            b(BTN_SQUARE).visible = scoped;
            b(BTN_L3).visible = false;
            b(BTN_R1).visible = editMode || weaponKind == 2;
            if (weaponArt == null) weaponArt = new Bitmap[]{
                    loadIcon(getContext(), R.drawable.ic_w_punch), loadIcon(getContext(), R.drawable.ic_w_throw),
                    loadIcon(getContext(), R.drawable.ic_shoot), loadIcon(getContext(), R.drawable.ic_w_detonator)};
            b(BTN_CIRCLE).icon = weaponArt[weaponKind];
        }
        // Enter/exit button shows what you're getting into or out of.
        if (!inShop && (currentContext == CONTEXT_ON_FOOT || currentContext == 2 || currentContext == 4)) {
            if (vehicleArt == null) vehicleArt = new Bitmap[]{
                    loadIcon(getContext(), R.drawable.ic_veh_car), loadIcon(getContext(), R.drawable.ic_veh_bike),
                    loadIcon(getContext(), R.drawable.ic_veh_boat), loadIcon(getContext(), R.drawable.ic_veh_chopper),
                    loadIcon(getContext(), R.drawable.ic_veh_plane)};
            b(BTN_TRIANGLE).icon = vehicleArt[vehicleKind];
        }
        // In game the minimap opens the pause menu, so no menu button there.
        if (isPlaying()) b(BTN_START).visible = false;
        if (leftStick.visible) drawStick(canvas, leftStick);
        if (rightStick.visible) drawStick(canvas, rightStick);

        for (Button btn : buttons) {
            if (!btn.visible) continue;

            if (btn.icon != null) {
                drawIconButton(canvas, btn);
            } else {
                // No icon art exists for these (AGACHAR, MIRAR ATRÁS, MISIÓN
                // EXTRA, the D-Pad arrows, L2/R2...), so they fall back to a
                // plain circle+label. 70/255 alpha made that fallback read
                // as a near-invisible ghost outline next to the fully-opaque
                // icon buttons -- easy to miss mid-gameplay, which is what
                // was actually behind reports of "no está el botón de R3"
                // (it was there, just impossible to see). Bumped closer to
                // the icon buttons' visual weight; drawIconButton()'s own
                // pressed-state circle uses 90, so 130/190 keeps the same
                // roughly 1.4x jump on press.
                fillPaint.setAlpha(btn.pressed ? 190 : 130);
                if (btn.roundedRect) {
                    canvas.drawRoundRect(btn.hitRect, 14f, 14f, fillPaint);
                    canvas.drawRoundRect(btn.hitRect, 14f, 14f, strokePaint);
                } else {
                    float r = btn.hitRect.width() / 2f;
                    canvas.drawCircle(btn.hitRect.centerX(), btn.hitRect.centerY(), r, fillPaint);
                    canvas.drawCircle(btn.hitRect.centerX(), btn.hitRect.centerY(), r, strokePaint);
                }
                float maxWidth = (btn.roundedRect ? btn.hitRect.width() : btn.hitRect.width() * 0.82f) - 8f;
                drawFittedLabel(canvas, btn.label, btn.hitRect.centerX(), btn.hitRect.centerY(), maxWidth, baseLabelSize);
            }

            if (editMode && btn == selectedButton) {
                drawSelectionRing(canvas, btn.hitRect.centerX(), btn.hitRect.centerY(),
                        btn.roundedRect ? btn.hitRect.width() / 2f + 10f : btn.hitRect.width() / 2f + 10f);
            }
        }

        if (editMode) {
            if (leftStick.visible && selectedStick == leftStick)
                drawSelectionRing(canvas, leftStick.center.x, leftStick.center.y, leftStick.baseRadius + 12f);
            if (rightStick.visible && selectedStick == rightStick)
                drawSelectionRing(canvas, rightStick.center.x, rightStick.center.y, rightStick.baseRadius + 12f);
        }

        drawEditToolbar(canvas);
        drawRenderScalePanel(canvas);
        drawHintButtons(canvas);
    }

    private void drawRenderScalePanel(Canvas canvas) {
        if (!RENDER_SCALE_UI_ENABLED) return;
        fillPaint.setAlpha(showRenderScalePanel ? 160 : 90);
        canvas.drawRoundRect(renderScaleBadgeRect, 10f, 10f, fillPaint);
        canvas.drawRoundRect(renderScaleBadgeRect, 10f, 10f, strokePaint);
        drawFittedLabel(canvas, renderScalePercent + "%", renderScaleBadgeRect.centerX(), renderScaleBadgeRect.centerY(),
                renderScaleBadgeRect.width() - 6f, baseLabelSize * 0.7f);

        if (!showRenderScalePanel) return;

        fillPaint.setAlpha(140);
        canvas.drawRoundRect(renderScaleCloseRect, 10f, 10f, fillPaint);
        canvas.drawRoundRect(renderScaleCloseRect, 10f, 10f, strokePaint);
        drawFittedLabel(canvas, "✕", renderScaleCloseRect.centerX(), renderScaleCloseRect.centerY(),
                renderScaleCloseRect.width() - 6f, baseLabelSize * 0.7f);

        fillPaint.setAlpha(renderScalePercent < RENDER_SCALE_MAX ? 140 : 60);
        canvas.drawRoundRect(renderScalePlusRect, 10f, 10f, fillPaint);
        canvas.drawRoundRect(renderScalePlusRect, 10f, 10f, strokePaint);
        drawFittedLabel(canvas, "+", renderScalePlusRect.centerX(), renderScalePlusRect.centerY(),
                renderScalePlusRect.width() - 6f, baseLabelSize * 0.7f);

        fillPaint.setAlpha(renderScalePercent > RENDER_SCALE_MIN ? 140 : 60);
        canvas.drawRoundRect(renderScaleMinusRect, 10f, 10f, fillPaint);
        canvas.drawRoundRect(renderScaleMinusRect, 10f, 10f, strokePaint);
        drawFittedLabel(canvas, "-", renderScaleMinusRect.centerX(), renderScaleMinusRect.centerY(),
                renderScaleMinusRect.width() - 6f, baseLabelSize * 0.7f);
    }

    // Reused every frame instead of allocated per button, same as the paints above.
    private final Rect iconSrcRect = new Rect();
    private final RectF iconDstRect = new RectF();
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    /**
     * Custom-art buttons (see icRun etc.) are complete button graphics with
     * their own circular bezel baked in, so this draws the bitmap in place
     * of the usual fillPaint circle + strokePaint ring + text label -- not
     * on top of them.
     */
    private void drawIconButton(Canvas canvas, Button btn) {
        RectF r = btn.hitRect;
        // The art is a complete round button, so it's always drawn as a
        // square -- sized to the hit area's smaller dimension, a hair over
        // so the art's own ring lines up with where a thumb actually expects
        // the edge to be -- never stretched to a non-square hitRect's own
        // aspect ratio (e.g. GAS/FRENO's pedal rects), which would squash it.
        float size = Math.min(r.width(), r.height()) * 1.08f;
        float cx = r.centerX();
        float cy = r.centerY();
        iconDstRect.set(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f);
        iconSrcRect.set(0, 0, btn.icon.getWidth(), btn.icon.getHeight());
        canvas.drawBitmap(btn.icon, iconSrcRect, iconDstRect, iconPaint);

        if (btn.pressed) {
            fillPaint.setAlpha(90);
            float cr = Math.max(iconDstRect.width(), iconDstRect.height()) / 2f;
            canvas.drawCircle(iconDstRect.centerX(), iconDstRect.centerY(), cr, fillPaint);
        }
    }

    private void drawSelectionRing(Canvas canvas, float cx, float cy, float radius) {
        int prevColor = strokePaint.getColor();
        float prevWidth = strokePaint.getStrokeWidth();
        strokePaint.setColor(Color.YELLOW);
        strokePaint.setStrokeWidth(5f);
        canvas.drawCircle(cx, cy, radius, strokePaint);
        strokePaint.setColor(prevColor);
        strokePaint.setStrokeWidth(prevWidth);
    }

    private void drawEditToolbar(Canvas canvas) {
        fillPaint.setAlpha(editMode ? 160 : 90);
        canvas.drawRoundRect(editToggleRect, 10f, 10f, fillPaint);
        canvas.drawRoundRect(editToggleRect, 10f, 10f, strokePaint);
        drawFittedLabel(canvas, editMode ? "DONE" : "⚙", editToggleRect.centerX(), editToggleRect.centerY(),
                editToggleRect.width() - 8f, baseLabelSize * 0.8f);

        if (!editMode) return;

        boolean hasSelection = selectedButton != null || selectedStick != null;
        fillPaint.setAlpha(hasSelection ? 140 : 60);
        canvas.drawRoundRect(shrinkRect, 10f, 10f, fillPaint);
        canvas.drawRoundRect(shrinkRect, 10f, 10f, strokePaint);
        drawFittedLabel(canvas, "-", shrinkRect.centerX(), shrinkRect.centerY(), shrinkRect.width() - 8f, baseLabelSize);

        canvas.drawRoundRect(growRect, 10f, 10f, fillPaint);
        canvas.drawRoundRect(growRect, 10f, 10f, strokePaint);
        drawFittedLabel(canvas, "+", growRect.centerX(), growRect.centerY(), growRect.width() - 8f, baseLabelSize);

        fillPaint.setAlpha(110);
        canvas.drawRoundRect(resetRect, 10f, 10f, fillPaint);
        canvas.drawRoundRect(resetRect, 10f, 10f, strokePaint);
        drawFittedLabel(canvas, "RESET", resetRect.centerX(), resetRect.centerY(), resetRect.width() - 8f, baseLabelSize * 0.8f);
    }

    /**
     * Draws (possibly multi-line, via "\n") text centered at (cx, cy), shrinking
     * the font until every line fits within maxWidth -- long words like
     * "FIRE" or "AIM" would otherwise spill out of a small button and
     * overlap its neighbors.
     */
    private void drawFittedLabel(Canvas canvas, String label, float cx, float cy, float maxWidth, float startSize) {
        String[] lines = label.split("\n");

        float size = startSize;
        labelPaint.setTextSize(size);
        float widest = 0f;
        for (String line : lines) widest = Math.max(widest, labelPaint.measureText(line));

        float minSize = startSize * 0.4f;
        while (widest > maxWidth && size > minSize) {
            size -= 2f;
            labelPaint.setTextSize(size);
            widest = 0f;
            for (String line : lines) widest = Math.max(widest, labelPaint.measureText(line));
        }

        float lineHeight = labelPaint.descent() - labelPaint.ascent();
        float totalHeight = lineHeight * lines.length;
        float y = cy - totalHeight / 2f - labelPaint.ascent();
        for (String line : lines) {
            canvas.drawText(line, cx, y, labelPaint);
            y += lineHeight;
        }

        labelPaint.setTextSize(startSize); // restore for the next button
    }

    private Bitmap stickBaseArt, stickKnobArt;
    private final RectF stickRect = new RectF();

    private void drawStick(Canvas canvas, Stick s) {
        if (stickBaseArt == null) {
            stickBaseArt = loadIcon(getContext(), R.drawable.ic_stick_base);
            stickKnobArt = loadIcon(getContext(), R.drawable.ic_stick_knob);
        }
        float r = s.baseRadius;
        stickRect.set(s.center.x - r, s.center.y - r, s.center.x + r, s.center.y + r);
        canvas.drawBitmap(stickBaseArt, null, stickRect, iconPaint);
        float k = s.knobRadius;
        stickRect.set(s.knob.x - k, s.knob.y - k, s.knob.x + k, s.knob.y + k);
        canvas.drawBitmap(stickKnobArt, null, stickRect, iconPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        int index = event.getActionIndex();
        int pointerId = event.getPointerId(index);

        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                handleDown(pointerId, event.getX(index), event.getY(index));
                break;

            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < event.getPointerCount(); i++) {
                    handleMove(event.getPointerId(i), event.getX(i), event.getY(i));
                }
                break;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL:
                if (pointerId == weaponPointerId) {
                    weaponPointerId = -1;
                    if (action != MotionEvent.ACTION_CANCEL) {
                        boolean back = event.getX(index) - weaponDownX < -height * 0.04f;
                        pulseButton(back ? BTN_L2 : BTN_R2);
                    }
                    break;
                }
                handleUp(pointerId);
                break;
        }

        invalidate();
        return true;
    }

    // Set while a finger drags the currently selected control in edit mode.
    private int editDragPointerId = -1;
    private float dragLastX, dragLastY;

    private void setRenderScalePercent(int percent) {
        percent = Math.max(RENDER_SCALE_MIN, Math.min(RENDER_SCALE_MAX, percent));
        if (percent == renderScalePercent) return;
        renderScalePercent = percent;
        layoutPrefs.edit().putInt(PREF_RENDER_SCALE, renderScalePercent).apply();
        try {
            nativeSetRenderScale(renderScalePercent);
        } catch (UnsatisfiedLinkError ignored) {
        }
    }

    // HUD weapon icon (top right, scales with screen height): tap or swipe
    // right = next weapon (R2), swipe left = previous (L2). On foot only.
    private int weaponPointerId = -1;
    private float weaponDownX;

    private boolean onWeaponIcon(float x, float y) {
        return x > width - height * 0.2f && x < width - height * 0.02f
                && y > height * 0.04f && y < height * 0.2f;
    }

    private void pulseButton(final int id) {
        nativeSetButton(id, true);
        contextPoller.postDelayed(() -> nativeSetButton(id, false), 100);
    }

    private boolean isPlaying() {
        return currentContext != 0 && currentContext != 3; // not menu, not cutscene
    }

    private void handleDown(int pointerId, float x, float y) {
        // Double tap the joystick knob to crouch or stand up.
        if (!editMode && currentContext == CONTEXT_ON_FOOT
                && Math.hypot(x - leftStick.center.x, y - leftStick.center.y) < leftStick.knobRadius * 1.3f) {
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastKnobTap < 300) {
                pulseButton(BTN_L3);
                lastKnobTap = 0;
            } else lastKnobTap = now;
        }
        // Tap the minimap (top left, scales with screen height) for the pause menu.
        if (!editMode && isPlaying() && x > height * 0.05f && x < height * 0.28f
                && y > height * 0.05f && y < height * 0.28f) {
            pulseButton(BTN_START);
            return;
        }
        if (!editMode && currentContext == CONTEXT_ON_FOOT && onWeaponIcon(x, y)) {
            weaponPointerId = pointerId;
            weaponDownX = x;
            return;
        }
        if (RENDER_SCALE_UI_ENABLED && renderScaleBadgeRect.contains(x, y)) {
            showRenderScalePanel = !showRenderScalePanel;
            layoutControls();
            return;
        }
        if (RENDER_SCALE_UI_ENABLED && showRenderScalePanel) {
            if (renderScaleCloseRect.contains(x, y)) {
                showRenderScalePanel = false;
                layoutControls();
                return;
            }
            if (renderScalePlusRect.contains(x, y)) {
                setRenderScalePercent(renderScalePercent + RENDER_SCALE_STEP);
                return;
            }
            if (renderScaleMinusRect.contains(x, y)) {
                setRenderScalePercent(renderScalePercent - RENDER_SCALE_STEP);
                return;
            }
        }

        if (editToggleRect.contains(x, y)) {
            editMode = !editMode;
            releaseAllInput();
            if (!editMode) {
                selectedButton = null;
                selectedStick = null;
            }
            layoutControls();
            return;
        }

        if (editMode) {
            if (shrinkRect.contains(x, y)) {
                adjustSelectedScale(-0.1f);
                return;
            }
            if (growRect.contains(x, y)) {
                adjustSelectedScale(0.1f);
                return;
            }
            if (resetRect.contains(x, y)) {
                resetCurrentContextLayout();
                return;
            }
            for (Button btn : buttons) {
                if (btn.visible && btn.hitRect.contains(x, y)) {
                    selectedButton = btn;
                    selectedStick = null;
                    editDragPointerId = pointerId;
                    dragLastX = x;
                    dragLastY = y;
                    return;
                }
            }
            if (leftStick.visible && within(leftStick, x, y)) {
                selectedStick = leftStick;
                selectedButton = null;
                editDragPointerId = pointerId;
                dragLastX = x;
                dragLastY = y;
                return;
            }
            if (rightStick.visible && within(rightStick, x, y)) {
                selectedStick = rightStick;
                selectedButton = null;
                editDragPointerId = pointerId;
                dragLastX = x;
                dragLastY = y;
                return;
            }
            // Tapped empty space in edit mode -- don't fall through to normal
            // gameplay press/menu-mouse handling below.
            return;
        }

        // Buttons win ties: a stick's "easy to grab" radius is deliberately
        // bigger than its drawn circle and can reach into a nearby button's
        // hitRect, but landing an exact tap inside a button should always
        // hit that button, not the stick behind it.
        for (Button btn : buttons) {
            if (btn.visible && btn.pointerId == -1 && btn.hitRect.contains(x, y)) {
                btn.pointerId = pointerId;
                setPressed(btn, isToggleButton(btn) ? !btn.pressed : true);
                if (currentContext == CONTEXT_CUTSCENE && btn.id == BTN_CROSS) {
                    // Skip is a one-shot action -- call it directly instead of
                    // relying on a synthesized Cross press making it through
                    // CPad's edge detection on the right frame (see
                    // TouchControls.cpp for why that was unreliable).
                    nativeSkipCutscene();
                }
                return;
            }
        }
        if (leftStick.visible && leftStick.pointerId == -1 && within(leftStick, x, y)) {
            leftStick.pointerId = pointerId;
            updateStick(leftStick, x, y);
            return;
        }
        // Anything else in gameplay is the swipe-to-look/aim pad: whole screen.
        if ((currentContext == CONTEXT_ON_FOOT || currentContext == CONTEXT_VEHICLE
                || currentContext == CONTEXT_HELICOPTER) && lookPointerId == -1) {
            lookPointerId = pointerId;
            lookLastX = x;
            lookLastY = y;
            return;
        }
        if (currentContext == CONTEXT_MENU && menuMousePointerId == -1) {
            menuMousePointerId = pointerId;
            nativeSetMenuMouse(x, y, true);
        }
    }

    private void handleMove(int pointerId, float x, float y) {
        if (editDragPointerId == pointerId) {
            float dx = x - dragLastX;
            float dy = y - dragLastY;
            dragLastX = x;
            dragLastY = y;
            if (selectedButton != null) {
                selectedButton.hitRect.offset(dx, dy);
                saveButtonOffset(selectedButton, dx, dy);
            } else if (selectedStick != null) {
                selectedStick.center.offset(dx, dy);
                selectedStick.knob.set(selectedStick.center.x, selectedStick.center.y);
                saveStickOffset(selectedStick, dx, dy);
            }
            return;
        }
        if (leftStick.pointerId == pointerId) {
            updateStick(leftStick, x, y);
        } else if (lookPointerId == pointerId) {
            float ref = Math.min(width, height);
            if (ref > 0f) {
                float scale = LOOK_SENSITIVITY / ref;
                float vScale = 1f;
                if (currentContext == CONTEXT_ON_FOOT) {
                    vScale = LOOK_SWIPE_UP_LOOKS_UP ? -LOOK_VERTICAL_SCALE : LOOK_VERTICAL_SCALE;
                    if (b(BTN_R1).pressed || b(BTN_CIRCLE).pressed) scale *= AIM_SENSITIVITY_SCALE;
                }
                nativeAddLook((x - lookLastX) * scale,
                              (y - lookLastY) * scale * vScale);
            }
            lookLastX = x;
            lookLastY = y;
        } else if (menuMousePointerId == pointerId) {
            nativeSetMenuMouse(x, y, true);
        }
    }

    private void handleUp(int pointerId) {
        if (editDragPointerId == pointerId) {
            editDragPointerId = -1;
            return;
        }
        if (leftStick.pointerId == pointerId) {
            leftStick.pointerId = -1;
            leftStick.knob.set(leftStick.center.x, leftStick.center.y);
            nativeSetStick(STICK_LEFT, 0f, 0f);
        }
        if (lookPointerId == pointerId) {
            lookPointerId = -1;
        }
        boolean openCheatBox = false;
        for (Button btn : buttons) {
            if (btn.pointerId == pointerId) {
                btn.pointerId = -1;
                if (!isToggleButton(btn))
                    setPressed(btn, false);
                if (btn.id == BTN_KEYBOARD && btn.visible && !editMode)
                    openCheatBox = true;
            }
        }
        if (menuMousePointerId == pointerId) {
            menuMousePointerId = -1;
            nativeSetMenuMouse(0f, 0f, false);
        }
        if (openCheatBox)
            showCheatMenu();
    }

    private AlertDialog cheatDialog;

    // The crosshair button (APUNTAR) is a toggle on foot: tap once to start
    // aiming, tap again to stop, instead of having to hold it. In a vehicle the
    // same button is the handbrake and stays hold-to-use.
    private static final boolean AIM_BUTTON_IS_TOGGLE = true;

    private boolean isToggleButton(Button btn) {
        return AIM_BUTTON_IS_TOGGLE && btn.id == BTN_R1 && currentContext == CONTEXT_ON_FOOT;
    }

    /**
     * Opens Android's on-screen keyboard in a small box. The letters typed are
     * fed, in order, to the game's own cheat matcher -- the same one the PC
     * keyboard uses -- so any cheat code works exactly as it would on PC.
     */
    private void showCheatDialog() {
        final Context ctx = getContext();
        if (!(ctx instanceof Activity) || ((Activity) ctx).isFinishing())
            return;
        if (cheatDialog != null && cheatDialog.isShowing())
            return;

        final float dp = getResources().getDisplayMetrics().density;

        final EditText input = new EditText(ctx);
        input.setHint("Type the cheat code");
        input.setSingleLine(true);
        // Plain upper-case text: no suggestions, no autocorrect, and no
        // full-screen keyboard that would hide the box in landscape.
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        input.setFilters(new InputFilter[]{new InputFilter.AllCaps(), new InputFilter.LengthFilter(40)});

        LinearLayout box = new LinearLayout(ctx);
        int pad = (int) (20 * dp);
        box.setPadding(pad, (int) (8 * dp), pad, 0);
        box.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        final AlertDialog dlg = new AlertDialog.Builder(ctx)
                .setTitle("Cheats")
                .setView(box)
                .setPositiveButton("ACTIVATE", null)
                .setNegativeButton("CANCEL", null)
                .create();

        final Runnable submit = new Runnable() {
            @Override
            public void run() {
                String code = input.getText().toString();
                for (int i = 0; i < code.length(); i++)
                    nativeCheatChar(code.charAt(i));
                dlg.dismiss();
            }
        };

        input.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                        && event.getAction() == KeyEvent.ACTION_DOWN;
                if (actionId == EditorInfo.IME_ACTION_DONE || enter) {
                    submit.run();
                    return true;
                }
                return false;
            }
        });

        cheatDialog = dlg;
        if (dlg.getWindow() != null) {
            dlg.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        dlg.show();
        // Set after show() so the dialog stays open on its own terms and the
        // ACTIVAR button runs the same path as the keyboard's Done key.
        dlg.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                submit.run();
            }
        });
        input.requestFocus();
    }

    /** Called on a context switch so nothing is left "stuck" pressed from the old layout. */
    private void releaseAllInput() {
        if (leftStick.pointerId != -1) {
            leftStick.pointerId = -1;
            leftStick.knob.set(leftStick.center.x, leftStick.center.y);
            nativeSetStick(STICK_LEFT, 0f, 0f);
        }
        lookPointerId = -1;
        for (Button btn : buttons) {
            if (btn.pointerId != -1 || btn.pressed) {
                btn.pointerId = -1;
                setPressed(btn, false);
            }
        }
        if (menuMousePointerId != -1) {
            menuMousePointerId = -1;
            nativeSetMenuMouse(0f, 0f, false);
        }
    }

    // In a car, steer with left/right arrow buttons instead of the analog
    // stick. false = the original analog stick.
    private static final boolean VEHICLE_STEER_ARROWS = true;

    // Digital arrows would otherwise slam the wheel to full lock instantly,
    // which spins a car out at speed. So a held arrow starts at this much lock
    // and ramps to full over about a quarter of a second.
    private static final float STEER_START = 0.45f;
    private static final float STEER_RAMP_PER_SEC = 2.0f;

    private int steerDir = 0;
    private float steerValue = 0f;
    private long steerLastMs = 0;

    private final Runnable steerTick = new Runnable() {
        @Override
        public void run() {
            if (steerDir == 0)
                return;
            long now = SystemClock.uptimeMillis();
            float dt = Math.min(0.05f, (now - steerLastMs) / 1000f);
            steerLastMs = now;
            float mag = Math.min(1f, Math.abs(steerValue) + STEER_RAMP_PER_SEC * dt);
            steerValue = steerDir * mag;
            nativeSetStick(STICK_LEFT, steerValue, 0f);
            postDelayed(this, 16);
        }
    };

    private void updateSteering() {
        int dir = (b(BTN_STEER_RIGHT).pressed ? 1 : 0) - (b(BTN_STEER_LEFT).pressed ? 1 : 0);
        removeCallbacks(steerTick);
        if (dir == 0) {
            steerDir = 0;
            steerValue = 0f;
            nativeSetStick(STICK_LEFT, 0f, 0f);
            return;
        }
        if (dir != steerDir)
            steerValue = dir * STEER_START;
        steerDir = dir;
        steerLastMs = SystemClock.uptimeMillis();
        nativeSetStick(STICK_LEFT, steerValue, 0f);
        postDelayed(steerTick, 16);
    }

    private void setPressed(Button btn, boolean pressed) {
        btn.pressed = pressed;
        if (btn.id == BTN_STEER_LEFT || btn.id == BTN_STEER_RIGHT) {
            updateSteering();
            return; // UI-only: drives the left stick, never a gamepad button
        }
        if (btn.id == BTN_KEYBOARD)
            return; // UI-only: handled in handleUp, never a gamepad button
        nativeSetButton(btn.id, pressed);
        if (pressed && !inShop && !scoped && !editMode && currentContext == CONTEXT_ON_FOOT && btn.id == BTN_CROSS) {
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastSprintTap < 350) pulseButton(BTN_SQUARE); // jump
            lastSprintTap = now;
        }
        // Driving: the left/right buttons also pull the trigger.
        if (currentContext == 2 && (btn.id == BTN_L2 || btn.id == BTN_R2)) {
            Button other = b(btn.id == BTN_L2 ? BTN_R2 : BTN_L2);
            nativeSetButton(BTN_CIRCLE, pressed || other.pointerId != -1 || b(BTN_CIRCLE).pointerId != -1);
        }
    }

    private boolean within(Stick s, float x, float y) {
        float dx = x - s.center.x;
        float dy = y - s.center.y;
        float r = s.baseRadius * 1.25f; // generous, but buttons above now win ties anyway (see handleDown)
        return dx * dx + dy * dy <= r * r;
    }

    private void updateStick(Stick s, float x, float y) {
        PointF origin = s.center;
        float dx = x - origin.x;
        float dy = y - origin.y;
        float dist = (float) Math.sqrt(dx * dx + dy * dy);
        float max = s.baseRadius;

        if (dist > max) {
            dx = dx / dist * max;
            dy = dy / dist * max;
        }

        s.knob.set(origin.x + dx, origin.y + dy);
        nativeSetStick(s.id, dx / max, dy / max);
    }
}
