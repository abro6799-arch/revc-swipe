//
// JNI bridge for the on-screen virtual gamepad (TouchControlsView.java).
// Just stores whatever the UI thread last reported; CaptureTouchPad() in
// skel/sdl2/sdl2.cpp reads it once per frame on the game thread.
//

#if defined ANDROID

#include <jni.h>
#include <mutex>
#include "AndroidMain.h"
#include "TouchControls.h"
#include "Frontend.h"
#include "PlayerPed.h"
#include "PlayerInfo.h"
#include "Pad.h"
#include "Vehicle.h"
#include "World.h"
#include "CutsceneMgr.h"
#include "General.h"
#include "ModelInfo.h"
#include "Streaming.h"
#include "Automobile.h"
#include "Bike.h"
#include "Boat.h"
#include <atomic>
#include "Pools.h"
#include "AudioManager.h"

static std::atomic<bool> g_PhoneRinging(false);
static std::atomic<bool> g_HideFire(false);
// 0 melee, 1 thrown, 2 aimable gun or camera, 3 detonator
static std::atomic<int> g_WeaponKind(0);
#include "Script.h"
#include "Text.h"
#include "Messages.h"
static std::atomic<bool> g_InShop(false);

// Game thread: while you browse, the shop script shows the price as a
// subtitle. Messages keep the pointer TheText returned, so compare pointers.
static void UpdateInShop(void)
{
	wchar *cost = TheText.Get("G_COST");
	wchar *replace = TheText.Get("HELP54"); // "...will replace your current weapon"
	wchar *now = CMessages::BriefMessages[0].m_pText;
	bool found = now == cost || now == replace;
	for (int i = 0; i < NUMBIGMESSAGES && !found; i++) {
		now = CMessages::BIGMessages[i].m_Stack[0].m_pText;
		found = now == cost || now == replace;
	}
	g_InShop = found;
}

static std::atomic<bool> g_NearVehicle(false);
static std::atomic<int> g_VehicleKind(0);
#include "Hud.h"
static std::atomic<int> g_HintButtons(0);
#include "Camera.h"
#include <mutex>
#include <string>
#include "Pickups.h"
static std::atomic<bool> g_Scoped(false);
static std::atomic<bool> g_CanSwap(false);
static std::mutex g_HintLock;
static std::string g_HintText;

// Game thread: hand the hint (without ~colour~ codes) and scope state to the UI.
static void UpdateHintText(void)
{
	std::string text;
	if (CHud::m_HelpMessageState != 0)
		for (int i = 0; i < HELP_MSG_LENGTH && CHud::m_HelpMessageToPrint[i]; i++) {
			wchar ch = CHud::m_HelpMessageToPrint[i];
			if (ch >= 128) { text.clear(); break; }
			if (ch == '~') {
				int j = i + 1;
				while (j < HELP_MSG_LENGTH && CHud::m_HelpMessageToPrint[j] && CHud::m_HelpMessageToPrint[j] != '~') j++;
				i = j;
				continue;
			}
			text += (char)ch;
		}
	std::lock_guard<std::mutex> lock(g_HintLock);
	g_HintText = text;
	int mode = TheCamera.Cams[TheCamera.ActiveCam].Mode;
	g_Scoped = mode == CCam::MODE_SNIPER || mode == CCam::MODE_CAMERA;
}

// Game thread: which touch buttons does the hint on screen mention?
static void UpdateHintButtons(void)
{
	static const char *const words[] = { "SPRINT", "ENTER", "FIRE", "JUMP", "AIM", "GAS", "BRAKE", "DRIFT", "HORN", "JOB" };
	int mask = 0;
	if (CHud::m_HelpMessageState != 0)
		for (int i = 0; i < HELP_MSG_LENGTH && CHud::m_HelpMessage[i]; i++)
			for (int w = 0; w < ARRAY_SIZE(words); w++) {
				int n = 0;
				while (words[w][n] && i + n < HELP_MSG_LENGTH && CHud::m_HelpMessage[i + n] == (wchar)words[w][n])
					n++;
				if (words[w][n] == '\0')
					mask |= 1 << w;
			}
	g_HintButtons = mask;
}

static int KindOfVehicle(CVehicle *v)
{
	int model = v->GetModelIndex();
	if (model == MI_SKIMMER || model == MI_DEADDODO)
		return 4;
	return v->IsBike() ? 1 : v->IsBoat() ? 2 : v->IsRealHeli() ? 3 : 0;
}

// Game thread only: is there a usable vehicle within reach of the player?
static void UpdateNearVehicle(void)
{
	bool found = false;
	float best = 1000000.0f;
	CVehiclePool *pool = CPools::GetVehiclePool();
	if (pool != nil && FindPlayerPed() != nil) {
		CVector me = FindPlayerCoors();
		for (int i = pool->GetSize() - 1; i >= 0; i--) {
			CVehicle *v = pool->GetSlot(i);
			if (v == nil || v->GetStatus() == STATUS_WRECKED)
				continue;
			// bounding radius lets big things (planes, boats) count from further out
			float dist = (v->GetPosition() - me).Magnitude();
			if (dist < v->GetBoundRadius() + 3.0f && dist < best) {
				best = dist;
				found = true;
				g_VehicleKind = KindOfVehicle(v);
			}
		}
	}
	if (FindPlayerPed() != nil && FindPlayerVehicle() != nil)
		g_VehicleKind = KindOfVehicle(FindPlayerVehicle());
	g_NearVehicle = found;
}

static std::atomic<int> g_SpawnModel(0);

// Game thread only: spawn the vehicle picked in the cheat menu, ahead of the player.
static void SpawnPickedVehicle(void)
{
	int model = g_SpawnModel.exchange(0);
	if (model < MI_FIRST_VEHICLE || model > MI_LAST_VEHICLE || FindPlayerPed() == nil)
		return;
	CStreaming::RequestModel(model, STREAMFLAGS_DONT_REMOVE);
	CStreaming::LoadAllRequestedModels(false);
	if (CStreaming::ms_aInfoForModel[model].m_loadState != STREAMSTATE_LOADED)
		return;
	CVehicle *veh;
	if (CModelInfo::IsBoatModel(model))
		veh = new CBoat(model, RANDOM_VEHICLE);
	else if (CModelInfo::IsBikeModel(model))
		veh = new CBike(model, RANDOM_VEHICLE);
	else
		veh = new CAutomobile(model, RANDOM_VEHICLE);
	CStreaming::SetModelIsDeletable(model);
	CStreaming::SetModelTxdIsDeletable(model);
	if (veh == nil)
		return;
	CVector pos = FindPlayerCoors() + FindPlayerPed()->GetForward() * 8.0f;
	pos.z += 2.0f;
	veh->SetPosition(pos);
	veh->SetStatus(STATUS_ABANDONED);
	veh->m_nDoorLock = CARLOCK_UNLOCKED;
	CWorld::Add(veh);
}

TouchPadState g_TouchState = {};

// Swipe-to-look accumulator, written by the UI thread, drained by the game thread.
static std::mutex g_LookMutex;
static float g_LookDX = 0.0f, g_LookDY = 0.0f;

// Cheat letters typed in the Java cheat box, waiting for the game thread.
static std::mutex g_CheatMutex;
static char g_CheatQueue[64];
static int g_CheatCount = 0;

void TouchProcessCheatQueue(void)
{
	SpawnPickedVehicle();
	UpdateNearVehicle();
	UpdateHintButtons();
	UpdateHintText();
	// counts down from 6 while the player stands on a weapon that needs a button press
	g_CanSwap = CPickups::PlayerOnWeaponPickup > 0;
	UpdateInShop();
	if (FindPlayerPed() != nil) {
		int w = FindPlayerPed()->GetWeapon()->m_eWeaponType;
		g_WeaponKind = w <= WEAPONTYPE_CHAINSAW ? 0 : w <= WEAPONTYPE_MOLOTOV ? 1
			: w == WEAPONTYPE_DETONATOR ? 3 : 2;
	}
	{
		// No separate fire button in cars and helicopters, except the armed ones.
		CVehicle *v = FindPlayerPed() ? FindPlayerVehicle() : nil;
		g_HideFire = v != nil && v->IsCar() && v->GetModelIndex() != MI_HUNTER
			&& v->GetModelIndex() != MI_RHINO && v->GetModelIndex() != MI_FIRETRUCK;
	}
	g_PhoneRinging = AudioManager.IsMobileRinging();
	char pending[64];
	int count;
	{
		std::lock_guard<std::mutex> lock(g_CheatMutex);
		count = g_CheatCount;
		for (int i = 0; i < count; i++)
			pending[i] = g_CheatQueue[i];
		g_CheatCount = 0;
	}
	for (int i = 0; i < count; i++)
		CPad::GetPad(0)->AddToPCCheatString(pending[i]);
}

// Mouse counts -> stick deflection, for the vehicle camera. Matches what the
// previous swipe build did (18 stick-units per screen side at 500 counts).
static const float kStickPerCount = 18.0f / 500.0f;

// The vehicle the player is controlling right now. During RC missions (the
// Toyz RC helicopter, plane and car) the game keeps the remote-controlled
// vehicle in its own slot, separate from whatever the player is sitting in
// (the van) or standing next to, so it has to be checked first.
static CVehicle *TouchControlledVehicle(void)
{
	CVehicle *remote = CWorld::Players[CWorld::PlayerInFocus].m_pRemoteVehicle;
	if (remote != nullptr)
		return remote;

	CPlayerPed *player = FindPlayerPed();
	if (player != nullptr && player->InVehicle())
		return player->m_pMyVehicle;

	return nullptr;
}

void TouchGetLook(float &mouseX, float &mouseY, float &stickX, float &stickY)
{
	float dx, dy;
	{
		std::lock_guard<std::mutex> lock(g_LookMutex);
		dx = g_LookDX;
		dy = g_LookDY;
		g_LookDX = g_LookDY = 0.0f;
	}

	mouseX = mouseY = stickX = stickY = 0.0f;

	if (FrontEndMenuManager.GetIsMenuActive())
		return;

	if (TouchControlledVehicle() != nullptr) {
		stickX = dx * kStickPerCount;
		stickY = dy * kStickPerCount;
		if (stickX < -1.0f) stickX = -1.0f; else if (stickX > 1.0f) stickX = 1.0f;
		if (stickY < -1.0f) stickY = -1.0f; else if (stickY > 1.0f) stickY = 1.0f;
	} else {
		mouseX = dx;
		mouseY = dy;
	}
}

// Keep in sync with TouchControlsView.BTN_* constants.
enum {
	BTN_CIRCLE = 0,
	BTN_CROSS,
	BTN_SQUARE,
	BTN_TRIANGLE,
	BTN_L1,
	BTN_R1,
	BTN_L2,
	BTN_R2,
	BTN_SELECT,
	BTN_START,
	BTN_L3,
	BTN_R3,
	BTN_DPAD_UP,
	BTN_DPAD_DOWN,
	BTN_DPAD_LEFT,
	BTN_DPAD_RIGHT,
};

JAVA_WRAPPER Java_com_revc_game_TouchControlsView_nativeSetStick(JNIEnv *env, jobject obj, jint stick, jfloat x, jfloat y)
{
	if (stick == 0) {
		g_TouchState.leftX = x;
		g_TouchState.leftY = y;
	} else {
		g_TouchState.rightX = x;
		g_TouchState.rightY = y;
	}
}

JAVA_WRAPPER Java_com_revc_game_TouchControlsView_nativeAddLook(JNIEnv *env, jobject obj, jfloat dx, jfloat dy)
{
	std::lock_guard<std::mutex> lock(g_LookMutex);
	g_LookDX += dx;
	g_LookDY += dy;
}

JAVA_WRAPPER Java_com_revc_game_TouchControlsView_nativeCheatChar(JNIEnv *env, jobject obj, jint c)
{
	// The cheat matcher only knows upper-case letters and digits.
	if (c >= 'a' && c <= 'z')
		c -= 'a' - 'A';
	if (!((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')))
		return;

	std::lock_guard<std::mutex> lock(g_CheatMutex);
	if (g_CheatCount < (int)sizeof(g_CheatQueue))
		g_CheatQueue[g_CheatCount++] = (char)c;
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_revc_game_TouchControlsView_nativeIsPhoneRinging(JNIEnv *env, jobject obj)
{
	return g_PhoneRinging ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_revc_game_TouchControlsView_nativeIsFireHidden(JNIEnv *env, jobject obj)
{
	return g_HideFire ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL Java_com_revc_game_TouchControlsView_nativeWeaponKind(JNIEnv *env, jobject obj)
{
	return g_WeaponKind;
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_revc_game_TouchControlsView_nativeIsInShop(JNIEnv *env, jobject obj)
{
	return g_InShop ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL Java_com_revc_game_TouchControlsView_nativeVehicleKind(JNIEnv *env, jobject obj)
{
	return g_VehicleKind;
}

extern "C" JNIEXPORT jint JNICALL Java_com_revc_game_TouchControlsView_nativeHintButtons(JNIEnv *env, jobject obj)
{
	return g_HintButtons;
}

extern "C" JNIEXPORT jstring JNICALL Java_com_revc_game_TouchControlsView_nativeHintText(JNIEnv *env, jobject obj)
{
	std::lock_guard<std::mutex> lock(g_HintLock);
	return env->NewStringUTF(g_HintText.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_revc_game_TouchControlsView_nativeCanSwap(JNIEnv *env, jobject obj)
{
	return g_CanSwap ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_revc_game_TouchControlsView_nativeIsScoped(JNIEnv *env, jobject obj)
{
	return g_Scoped ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_revc_game_TouchControlsView_nativeIsNearVehicle(JNIEnv *env, jobject obj)
{
	return g_NearVehicle ? JNI_TRUE : JNI_FALSE;
}

JAVA_WRAPPER Java_com_revc_game_TouchControlsView_nativeSpawnVehicle(JNIEnv *env, jobject obj, jint model)
{
	g_SpawnModel = model;
}

JAVA_WRAPPER Java_com_revc_game_TouchControlsView_nativeSetMenuMouse(JNIEnv *env, jobject obj, jfloat x, jfloat y, jboolean down)
{
	g_TouchState.menuMouseX = x;
	g_TouchState.menuMouseY = y;
	g_TouchState.menuMouseDown = down;
}

JAVA_WRAPPER Java_com_revc_game_TouchControlsView_nativeSetButton(JNIEnv *env, jobject obj, jint button, jboolean pressed)
{
	switch (button) {
		case BTN_CIRCLE:      g_TouchState.circle = pressed; break;
		case BTN_CROSS:       g_TouchState.cross = pressed; break;
		case BTN_SQUARE:      g_TouchState.square = pressed; break;
		case BTN_TRIANGLE:    g_TouchState.triangle = pressed; break;
		case BTN_L1:          g_TouchState.leftShoulder1 = pressed; break;
		case BTN_R1:          g_TouchState.rightShoulder1 = pressed; break;
		case BTN_L2:          g_TouchState.leftShoulder2 = pressed; break;
		case BTN_R2:          g_TouchState.rightShoulder2 = pressed; break;
		case BTN_SELECT:      g_TouchState.select = pressed; break;
		case BTN_START:       g_TouchState.start = pressed; break;
		case BTN_L3:          g_TouchState.leftStickClick = pressed; break;
		case BTN_R3:          g_TouchState.rightStickClick = pressed; break;
		case BTN_DPAD_UP:     g_TouchState.dpadUp = pressed; break;
		case BTN_DPAD_DOWN:   g_TouchState.dpadDown = pressed; break;
		case BTN_DPAD_LEFT:   g_TouchState.dpadLeft = pressed; break;
		case BTN_DPAD_RIGHT:  g_TouchState.dpadRight = pressed; break;
		default: break;
	}
}

// The SALTAR button calls this directly instead of simulating a Cross press.
// CCutsceneMgr::Update()'s own skip check additionally requires
// TheCamera.Cams[...].Mode == CCam::MODE_FLYBY and ms_cutsceneLoadStatus ==
// CUTSCENE_LOADING_0 to even look at input that frame, on top of routing
// through CPad's OldState/NewState edge detection -- too many ways for a
// synthetic press to land on the wrong frame and be missed. Call the actual
// skip function ourselves; the only thing worth preserving from that check
// is not skipping the finale, which is deliberately not skippable.
extern "C" JNIEXPORT void JNICALL
Java_com_revc_game_TouchControlsView_nativeSkipCutscene(JNIEnv *env, jobject obj)
{
	if (!CCutsceneMgr::IsRunning())
		return;
	if (!CGeneral::faststricmp(CCutsceneMgr::GetCutsceneName(), "finale"))
		return; // faststricmp returns false when the strings match

	CCutsceneMgr::FinishCutscene();
}

// 0 = frontend/menu, 1 = on foot, 2 = in a vehicle, 3 = cutscene playing.
// Polled from Java on a timer to decide which touch layout to show.
extern "C" JNIEXPORT jint JNICALL
Java_com_revc_game_TouchControlsView_nativeGetGameContext(JNIEnv *env, jobject obj)
{
	if (FrontEndMenuManager.GetIsMenuActive())
		return 0;

	// Cutscenes take control away from the player entirely; showing movement/
	// action buttons during one is just confusing. CCutsceneMgr::Update()
	// already skips on CPad::GetPad(0)->GetCrossJustDown() (or Start during
	// the intro) -- we just need a big, obvious button wired to the same
	// Cross press.
	if (CCutsceneMgr::IsRunning())
		return 3;

	CVehicle *veh = TouchControlledVehicle();
	if (veh != nullptr) {
		// 4 = a helicopter or plane, real or RC: flown with the analog stick
		// (pitch + roll need both axes), not the steering arrows.
		// Any other vehicle is 2.
		//
		// RC toys are all created as plain CAutomobile objects (see
		// CRemote::GivePlayerRemoteControlledCar), so the RC helicopter is not
		// IsHeli(); the game only knows what it is from its appearance.
		eVehicleAppearance look = veh->GetVehicleAppearance();
		if (veh->IsHeli() || veh->IsPlane() ||
		    look == VEHICLE_APPEARANCE_HELI || look == VEHICLE_APPEARANCE_PLANE)
			return 4;
		return 2;
	}

	return 1;
}

#endif
