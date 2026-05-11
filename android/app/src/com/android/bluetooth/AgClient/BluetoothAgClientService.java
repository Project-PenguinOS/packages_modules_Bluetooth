/*
 * Copyright (c) 2025 Qualcomm Innovation Center, Inc. All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause-Clear
 */

package com.android.bluetooth.agClient;

import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothHeadsetClient;
import android.bluetooth.BluetoothHeadsetClientCall;
import android.bluetooth.BluetoothProfile;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.util.Log;
import androidx.annotation.VisibleForTesting;
import com.android.bluetooth.btservice.AdapterService;
import com.android.bluetooth.hfp.HeadsetService;
import com.android.bluetooth.hfpclient.HeadsetClientService;
import com.android.bluetooth.hfpclient.HfpClientCall;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;



public class BluetoothAgClientService extends Service {
   private static final String TAG = "BluetoothAgClientService";

   // -----------------------------------------------------------------------
   // Handler message constants
   // -----------------------------------------------------------------------
   private static final int CONNECT_AG_AUDIO     = 1;
   private static final int CONNECT_CLIENT_AUDIO = 2;
   private static final int FETCH_CALL_DETAILS   = 3;

   // -----------------------------------------------------------------------
   // Call-indicator event constants
   // -----------------------------------------------------------------------
   private static final int INCOMING_INDICATORS    = 1;
   private static final int OUTGOING_INDICATORS    = 2;
   private static final int CALL_ACTIVE_INDICATORS = 3;
   private static final int CALL_HELD_INDICATORS   = 4;
   private static final int CALL_END_INDICATORS    = 5;

   // -----------------------------------------------------------------------
   // HFP call-state constants (mirror BluetoothHeadsetClientCall states)
   // -----------------------------------------------------------------------
   private static final int CALL_STATE_ACTIVE   = 0;
   private static final int CALL_STATE_HELD     = 1;
   private static final int CALL_STATE_DIALING  = 2;
   private static final int CALL_STATE_ALERTING = 3;
   private static final int CALL_STATE_INCOMING = 4;
   private static final int CALL_STATE_IDLE     = 6;

   // Default TON/NPI for ringing address (128 = unknown/international)
   private static final int RINGING_ADDRESS_TYPE = 128;

   // -----------------------------------------------------------------------
   // Singleton
   // -----------------------------------------------------------------------
   private static BluetoothAgClientService sBluetoothAgClientService;

   // -----------------------------------------------------------------------
   // Service dependencies  (initialised in onCreate so the Context is ready)
   // -----------------------------------------------------------------------
   private AdapterService mAdapterService;

   // -----------------------------------------------------------------------
   // SCO / connection state  (volatile – written on main thread, read on
   // AgClientHandler thread)
   // -----------------------------------------------------------------------
   private volatile boolean mHeadsetAGSco          = false;
   private volatile boolean mHeadsetClientSco       = false;
   private volatile boolean mHeadsetAGConnection    = false;
   private volatile boolean mHeadsetClientConnection = false;
   private volatile boolean mPendingAgSco           = false;
   private volatile BluetoothDevice mActiveAGDevice = null;
   private volatile BluetoothDevice mActiveHFDevice = null;

   // -----------------------------------------------------------------------
   // Handler / thread
   // -----------------------------------------------------------------------
   private AgClientHandler mHandler = null;
   private HandlerThread   mHandlerThread;
   private boolean         mHeadsetConnectFlag = false;

   // -----------------------------------------------------------------------
   // Call state
   // -----------------------------------------------------------------------
   private int     mNumActiveCalls             = 0;
   private int     mNumHeldCalls               = 0;
   private int     mCallState                  = CALL_STATE_IDLE;
   private String  mRingingAddress             = "";
   private String  mRingingName                = null;
   private boolean isOutgoingCall              = false;
   private boolean mSendFakeIndicatorsDuringSlc = false;
   private int     mSendFakeEvent              = 0;

   // Cached HF call list
   private List<BluetoothHeadsetClientCall> mUpdatecurrentHFCalls = new ArrayList<>();


   /**
    * Listens to connections and disconnections of the BluetoothHeadset (AG) profile proxy.
    * Caches the proxy so the service can call AG-side APIs directly when needed.
    */
   @VisibleForTesting
   public BluetoothProfile.ServiceListener mProfileListener =
           new BluetoothProfile.ServiceListener() {
               @Override
               public void onServiceConnected(int profile, BluetoothProfile proxy) {
                   Log.d(TAG, "onServiceConnected: profile: " + profile);
                   Log.d(TAG, "onServiceConnected: profile=" + profile + " (no-op)");
               }

               @Override
               public void onServiceDisconnected(int profile) {
                   Log.d(TAG, "onServiceDisconnected: profile: " + profile);
                   Log.d(TAG, "onServiceDisconnected: profile=" + profile + " (no-op)");
               }
           };

   public static synchronized BluetoothAgClientService getBluetoothAgClientService() {
      return sBluetoothAgClientService;
   }

   @VisibleForTesting
   public static synchronized void setBluetoothAgClientService(BluetoothAgClientService instance) {
      if (instance == null) {
          Log.e(TAG, "setBluetoothAgClientService() - instance is null");
             return;
         }
         Log.d(TAG, "setBluetoothAgClientService() - set service to " + instance);
         sBluetoothAgClientService = instance;
    }

   @Override
   public void onCreate() {
       Log.d(TAG, "onCreate()");
       // Initialise AdapterService here so the Service Context is fully ready.
       mAdapterService = AdapterService.deprecatedGetAdapterService();
       setBluetoothAgClientService(this);
       initHandlerThread();
       initProfileProxy();
   }

   @Override
   public int onStartCommand(Intent intent, int flags, int startId) {
       Log.d(TAG, "onStartCommand()");
       setBluetoothAgClientService(this);
       initProfileProxy();
       return START_NOT_STICKY;
   }

   /** Starts the background handler thread (idempotent). */
   private void initHandlerThread() {
       if (mHandler == null) {
           Log.w(TAG, "initHandlerThread(): starting AgClientHandler thread");
           mHandlerThread = new HandlerThread("AgClientHandler");
           mHandlerThread.start();
           mHandler = new AgClientHandler(mHandlerThread.getLooper());
       }
   }

   /** Registers the HEADSET profile proxy exactly once (idempotent). */
   private void initProfileProxy() {
       if (!mHeadsetConnectFlag) {
           Log.d(TAG, "initProfileProxy(): requesting HEADSET profile proxy");
           BluetoothAdapter.getDefaultAdapter()
                   .getProfileProxy(this, mProfileListener, BluetoothProfile.HEADSET);
           mHeadsetConnectFlag = true;
    }
   }

   @Override
   public IBinder onBind(Intent intent) {
       Log.d(TAG, "onBind()");
       //IBinder binder = super.onBind(intent);
       return null;
   }

   @Override
   public boolean onUnbind(Intent intent) {
       Log.d(TAG, "onUnbind() - calling cleanup");
       //cleanup();
       return super.onUnbind(intent);
   }

   @Override
   public void onDestroy() {
       Log.d(TAG, "onDestroy()");
       // Stop the handler thread cleanly.
       if (mHandler != null) {
           Log.d(TAG, "onDestroy(): stopping AgClientHandler");
           mHandler.removeCallbacksAndMessages(null);
           Looper looper = mHandler.getLooper();
           if (looper != null) {
               looper.quit();
           }
           mHandler = null;
       }
       if (mHandlerThread != null) {
           mHandlerThread.quit();
           mHandlerThread = null;
       }
       // Reset all state.
       sBluetoothAgClientService  = null;
       isOutgoingCall             = false;
       mCallState                 = CALL_STATE_IDLE;
       mRingingName               = null;
       mNumActiveCalls            = 0;
       mNumHeldCalls              = 0;
       mActiveAGDevice            = null;
       mActiveHFDevice            = null;
       mPendingAgSco              = false;
       mHeadsetAGConnection       = false;
       mHeadsetClientConnection   = false;
       mHeadsetAGSco              = false;
       mHeadsetClientSco          = false;
       mSendFakeIndicatorsDuringSlc = false;
       mSendFakeEvent             = 0;
       mHeadsetConnectFlag        = false;
       mUpdatecurrentHFCalls.clear();
   }

   // =========================================================================
   // Inner handler class
   // =========================================================================
   class AgClientHandler extends Handler {
       AgClientHandler(Looper looper) {
           super(looper);
       }

       @Override
       public void handleMessage(Message msg) {
           Log.d(TAG, "handleMessage(): msg.what=" + msg.what);
           BluetoothDevice device = (BluetoothDevice) msg.obj;
           switch (msg.what) {
               case CONNECT_AG_AUDIO -> handleConnectAgAudio();
               case CONNECT_CLIENT_AUDIO -> handleConnectClientAudio(device);
               case FETCH_CALL_DETAILS -> handleFetchCallDetails(device, msg.arg1);
               default -> Log.w(TAG, "handleMessage(): unknown msg.what=" + msg.what);
           }
       }

       // -------------------------------------------------------------------
       // CONNECT_AG_AUDIO
       // -------------------------------------------------------------------
       private void handleConnectAgAudio() {
           if (mHeadsetClientSco) {
               // Client SCO is already up — connect AG SCO immediately via the native
               // interface directly. This bypasses the isScoManagedByAudio guard in
               // connectAudio(device) which would silently no-op the call, and also
               // avoids re-entering the AG-Client routing logic in connectAudio().
               Log.d(TAG, "handleConnectAgAudio(): Client SCO active, connecting AG SCO now");
               connectAgScoNative();
               mPendingAgSco = false;
           } else {
               List<BluetoothHeadsetClientCall> currentHfCalls =
                       getCurrentHfCalls(mActiveHFDevice);
               if (mHeadsetClientConnection && currentHfCalls != null
                       && !currentHfCalls.isEmpty()) {
                   // Active HF calls exist — Client SCO must come up first.
                   Log.d(TAG, "handleConnectAgAudio(): deferring AG SCO until Client SCO is ready");
                   mPendingAgSco = true;
               } else {
                   // No HF calls — connect AG SCO directly via native interface.
                   Log.d(TAG, "handleConnectAgAudio(): no HF calls, connecting AG SCO directly");
                   mPendingAgSco = false;
                   connectAgScoNative();
               }
           }
       }

       /**
        * Opens AG-side SCO by calling {@link HeadsetService#connectAgClientAudio(BluetoothDevice)}
        * which goes directly to the native interface, bypassing the isScoManagedByAudio guard.
        */
       private void connectAgScoNative() {
           HeadsetService hs = mAdapterService.getHeadsetService().orElse(null);
           if (hs == null) {
               Log.e(TAG, "connectAgScoNative(): HeadsetService is null, cannot open AG SCO");
               return;
           }
           boolean result = hs.connectAgClientAudio(mActiveAGDevice);
           Log.d(TAG, "connectAgScoNative(): connectAgClientAudio() returned " + result);
       }

       // -------------------------------------------------------------------
       // CONNECT_CLIENT_AUDIO
       // -------------------------------------------------------------------
       private void handleConnectClientAudio(BluetoothDevice device) {
           if (mHeadsetClientSco) {
               Log.d(TAG, "handleConnectClientAudio(): Client SCO already connected, ignoring");
               return;
           }
           if (mHeadsetAGSco) {
               // AG SCO is active — disconnect it before bringing up Client SCO
               // to avoid simultaneous SCO links on the same controller.
               Log.d(TAG, "handleConnectClientAudio(): AG SCO active, disconnecting before Client SCO");
               HeadsetService hs = mAdapterService.getHeadsetService().orElse(null);
               if (hs != null) {
                   hs.disconnectAudio();
               } else {
                   Log.e(TAG, "handleConnectClientAudio(): HeadsetService is null, cannot disconnect AG SCO");
               }
               // Client SCO will be triggered once AG SCO disconnect is confirmed
               // via UpdateProfileAudioConnectionStatus().
               return;
           }
           // Normal path — no AG SCO conflict.
           HeadsetClientService hcs =
                   mAdapterService.getHeadsetClientService().orElse(null);
           if (hcs == null) {
               Log.e(TAG, "handleConnectClientAudio(): HeadsetClientService is null, aborting");
               return;
           }
           hcs.connectAudioFromAgClient(device);
       }

       // -------------------------------------------------------------------
       // FETCH_CALL_DETAILS
       // -------------------------------------------------------------------
       private void handleFetchCallDetails(BluetoothDevice device, int event) {
           if (!mSendFakeIndicatorsDuringSlc) {
               Log.d(TAG, "handleFetchCallDetails(): no pending fake indicators, skipping");
               return;
           }
           Log.d(TAG, "handleFetchCallDetails(): dispatching deferred event=" + event);
           dispatchFakeCallIndicators(device, event);
           mSendFakeIndicatorsDuringSlc = false;
           mSendFakeEvent = 0;
       }
   }

   /**
    * Called by HeadsetService / HeadsetClientService when an ACL connection state changes.
    *
    * @param device    the remote Bluetooth device
    * @param profile   {@link BluetoothProfile#HEADSET} or {@link BluetoothProfile#HEADSET_CLIENT}
    * @param fromState previous connection state
    * @param toState   new connection state
    */
   public void updateProfileConnectionStatus(
           BluetoothDevice device, int profile, int fromState, int toState) {
       Log.d(TAG, "updateProfileConnectionStatus(): profile=" + profile
               + " from=" + fromState + " to=" + toState);

       if (profile == BluetoothProfile.HEADSET) {
           if (fromState != BluetoothProfile.STATE_CONNECTED
                   && toState == BluetoothProfile.STATE_CONNECTED) {
               Log.d(TAG, "updateProfileConnectionStatus(): AG (HEADSET) connected");
               mHeadsetAGConnection = true;
           } else {
               Log.d(TAG, "updateProfileConnectionStatus(): AG (HEADSET) disconnected");
               mActiveAGDevice     = null;
               mHeadsetAGConnection = false;
               notifyAgClientConnectionStatus(false);
           }

       } else if (profile == BluetoothProfile.HEADSET_CLIENT) {
           if (fromState != BluetoothProfile.STATE_CONNECTED
                   && toState == BluetoothProfile.STATE_CONNECTED) {
               Log.d(TAG, "updateProfileConnectionStatus(): HF Client (HEADSET_CLIENT) connected");
               mHeadsetClientConnection = true;
               mActiveHFDevice          = device;

           } else if (fromState == BluetoothProfile.STATE_CONNECTED
                   && (toState == BluetoothProfile.STATE_DISCONNECTED
                   ||  toState == BluetoothProfile.STATE_DISCONNECTING)) {
               Log.d(TAG, "updateProfileConnectionStatus(): HF Client disconnecting/disconnected");
               if (mHeadsetAGSco || mHeadsetClientSco) {
                   Log.d(TAG, "updateProfileConnectionStatus(): SCO active during disconnect "
                           + "— sending CALL_END fake indicators");
                   dispatchFakeCallIndicators(mActiveHFDevice, CALL_END_INDICATORS);
                   HeadsetService hs = mAdapterService.getHeadsetService().orElse(null);
                   if (hs != null) {
                       Log.d(TAG, "updateProfileConnectionStatus(): disconnecting AG SCO");
                       hs.disconnectAudio();
                   }
               }
               mActiveHFDevice          = null;
               mHeadsetClientConnection = false;
               notifyAgClientConnectionStatus(false);
           }
       }

       // Notify HeadsetService once both profiles are simultaneously connected.
       if (mHeadsetAGConnection && mHeadsetClientConnection) {
           notifyAgClientConnectionStatus(true);
       }
   }

   /** Forwards the dual-profile connection status to HeadsetService. */
   private void notifyAgClientConnectionStatus(boolean connected) {
       HeadsetService hs = mAdapterService.getHeadsetService().orElse(null);
       if (hs != null) {
           hs.SetAGClientConnectionStatus(connected);
       }
   }

   /**
    * Called by HeadsetService / HeadsetClientService when an SCO audio state changes.
    *
    * @param device    the remote Bluetooth device
    * @param profile   {@link BluetoothProfile#HEADSET} or {@link BluetoothProfile#HEADSET_CLIENT}
    * @param fromState previous audio state
    * @param toState   new audio state
    */
   public void updateProfileAudioConnectionStatus(
           BluetoothDevice device, int profile, int fromState, int toState) {
       Log.d(TAG, "updateProfileAudioConnectionStatus(): profile=" + profile
               + " from=" + fromState + " to=" + toState);

       if (profile == BluetoothProfile.HEADSET) {
           if (fromState != BluetoothHeadset.STATE_AUDIO_CONNECTED
                   && toState == BluetoothHeadset.STATE_AUDIO_CONNECTED) {
               Log.d(TAG, "updateProfileAudioConnectionStatus(): AG SCO connected");
               mHeadsetAGSco   = true;
               mActiveAGDevice = device;
           } else {
               Log.d(TAG, "updateProfileAudioConnectionStatus(): AG SCO disconnected");
               mHeadsetAGSco = false;
           }

       } else if (profile == BluetoothProfile.HEADSET_CLIENT) {
           if (fromState != BluetoothHeadsetClient.STATE_AUDIO_CONNECTED
                   && toState == BluetoothHeadsetClient.STATE_AUDIO_CONNECTED) {
               Log.d(TAG, "updateProfileAudioConnectionStatus(): HF Client SCO connected");
               mHeadsetClientSco = true;
               mActiveHFDevice   = device;

               HeadsetService hs = mAdapterService.getHeadsetService().orElse(null);
               if (hs != null) {
                   hs.SetHfClientScoConnectionStatus(true);
               }
               // Unblock any deferred AG SCO connection.
               if (mPendingAgSco) {
                   Log.d(TAG, "updateProfileAudioConnectionStatus(): Client SCO up, "
                           + "triggering pending AG SCO");
                   postHandlerMessage(CONNECT_AG_AUDIO, null, 0);
               }
               // Dispatch any deferred fake call indicators.
               if (mSendFakeIndicatorsDuringSlc) {
                   Log.d(TAG, "updateProfileAudioConnectionStatus(): Client SCO up, "
                           + "dispatching deferred fake indicators event=" + mSendFakeEvent);
                   postHandlerMessage(FETCH_CALL_DETAILS, mActiveHFDevice, mSendFakeEvent);
               }
           } else {
               Log.d(TAG, "updateProfileAudioConnectionStatus(): HF Client SCO disconnected");
               mHeadsetClientSco = false;
           }
       }
   }

   /** Returns {@code true} when both AG and HF-Client SCO links are simultaneously active. */
   public boolean getAGClientConnectionStatus() {
       return mHeadsetAGSco && mHeadsetClientSco;
   }

   /**
    * Dials an outgoing call via the HF-Client profile.
    *
    * @param number the phone number to dial
    */
   public void dialOutgoingCall(String number) {
       Log.d(TAG, "dialOutgoingCall(): number=" + number);
       HeadsetClientService hcs =
               mAdapterService.getHeadsetClientService().orElse(null);
       if (hcs == null) {
           Log.e(TAG, "dialOutgoingCall(): HeadsetClientService is null, cannot dial");
           return;
       }
       HfpClientCall call = hcs.dial(mActiveHFDevice, number);
       Log.d(TAG, "dialOutgoingCall(): HfpClientCall=" + call);
   }

   /** Requests AG-side SCO connection (serialised through the handler thread). */
   public void connectAgAudio(BluetoothDevice device) {
       Log.d(TAG, "connectAgAudio(): device=" + device);
       mActiveAGDevice = device;
       postHandlerMessage(CONNECT_AG_AUDIO, device, 0);
   }

   /** Requests HF-Client SCO connection (serialised through the handler thread). */
   public void connectClientAudio(BluetoothDevice device) {
       Log.d(TAG, "connectClientAudio(): device=" + device);
       mActiveHFDevice = device;
       postHandlerMessage(CONNECT_CLIENT_AUDIO, device, 0);
   }

   /**
    * Helper that safely posts a message to the handler thread.
    * Guards against posting after {@link #onDestroy()} has nulled the handler.
    */
   private void postHandlerMessage(int what, BluetoothDevice device, int arg1) {
       if (mHandler == null) {
           Log.e(TAG, "postHandlerMessage(): handler is null (service destroyed?), dropping what="
                   + what);
           return;
       }
       Message msg = mHandler.obtainMessage(what, arg1, 0, device);
       mHandler.sendMessage(msg);
   }

   /**
    * Fetches the current HF call list from {@link HeadsetClientService} and caches it.
    *
    * @param device the HF-Client remote device
    * @return the live call list, or an empty list if the service is unavailable
    */
   public List<BluetoothHeadsetClientCall> getCurrentHfCalls(BluetoothDevice device) {
       Log.d(TAG, "getCurrentHfCalls(): device=" + device);
       HeadsetClientService hcs =
               mAdapterService.getHeadsetClientService().orElse(null);
       if (hcs == null) {
           Log.e(TAG, "getCurrentHfCalls(): HeadsetClientService is null");
           return Collections.emptyList();
       }
       mUpdatecurrentHFCalls = hcs.getCurrentHfCalls(device);
       return Collections.unmodifiableList(mUpdatecurrentHFCalls);
   }

   /**
    * Synthesises telephony call-state notifications to the AG side based on what the
    * HF-Client side currently sees.  This bridges the gap between the two profiles so
    * that the remote headset (AG side) receives correct call indicators.
    *
    * <p>If the call list is not yet available (SLC not fully established), the event is
    * deferred and replayed once the Client SCO comes up.
    *
    * @param device the HF-Client remote device to query for current calls
    * @param event  one of the {@code *_INDICATORS} constants
    */
   public void dispatchFakeCallIndicators(BluetoothDevice device, int event) {
       Log.d(TAG, "dispatchFakeCallIndicators(): event=" + event);
       List<BluetoothHeadsetClientCall> currentCalls = getCurrentHfCalls(device);
       if (currentCalls == null) {
           // Call list not ready yet — defer until Client SCO is established.
           Log.d(TAG, "dispatchFakeCallIndicators(): call list null, deferring event=" + event);
           mSendFakeIndicatorsDuringSlc = true;
           mSendFakeEvent = event;
           return;
       }

       Log.d(TAG, "dispatchFakeCallIndicators(): call list available, processing");
       fetchCallDetailsToUpdate(currentCalls);

       HeadsetService hs = mAdapterService.getHeadsetService().orElse(null);
       if (hs == null) {
           Log.e(TAG, "dispatchFakeCallIndicators(): HeadsetService is null, cannot send indicators");
           return;
       }

       switch (event) {
           case INCOMING_INDICATORS, OUTGOING_INDICATORS -> {
               // Indicators for these events come directly from telephony — nothing to fake.
               Log.d(TAG, "dispatchFakeCallIndicators(): INCOMING/OUTGOING — no fake needed");
           }
           case CALL_ACTIVE_INDICATORS -> dispatchCallActiveIndicators(hs);
           case CALL_HELD_INDICATORS   -> dispatchCallHeldIndicators(hs);
           case CALL_END_INDICATORS    -> dispatchCallEndIndicators(hs);
           default -> Log.w(TAG, "dispatchFakeCallIndicators(): unknown event=" + event);
       }
   }

   /**
    * Sends the DIALING → ALERTING sequence (outgoing) or INCOMING indicator to the AG.
    * Called for {@link #CALL_ACTIVE_INDICATORS}.
    */
   private void dispatchCallActiveIndicators(HeadsetService hs) {
       if (isOutgoingCall) {
           // Step 1: Dialing
           mNumActiveCalls = 0;
           mNumHeldCalls   = 0;
           mCallState      = CALL_STATE_DIALING;
           mRingingAddress = "";
           hs.phoneStateChanged(mNumActiveCalls, mNumHeldCalls, mCallState,
                   mRingingAddress, RINGING_ADDRESS_TYPE, mRingingName, false);
           // Step 2: Alerting (remote is ringing)
           mCallState = CALL_STATE_ALERTING;
           hs.phoneStateChanged(mNumActiveCalls, mNumHeldCalls, mCallState,
                   mRingingAddress, RINGING_ADDRESS_TYPE, mRingingName, false);
           // Step 3: Active
           mNumActiveCalls = 1;
           mCallState      = CALL_STATE_ACTIVE;
           hs.phoneStateChanged(mNumActiveCalls, mNumHeldCalls, mCallState,
                   mRingingAddress, RINGING_ADDRESS_TYPE, mRingingName, false);
       } else {
           // Incoming call becoming active.
           mNumActiveCalls = 1;
           mNumHeldCalls   = 0;
           mCallState      = CALL_STATE_INCOMING;
           mRingingAddress = "";
           hs.phoneStateChanged(mNumActiveCalls, mNumHeldCalls, mCallState,
                   mRingingAddress, RINGING_ADDRESS_TYPE, mRingingName, false);
       }
   }

   /**
    * Sends the correct held-call indicator to the AG.
    * Called for {@link #CALL_HELD_INDICATORS}.
    */
   private void dispatchCallHeldIndicators(HeadsetService hs) {
       mNumActiveCalls = 0;
       mNumHeldCalls   = 1;
       mCallState      = CALL_STATE_HELD;
       mRingingAddress = "";
       hs.phoneStateChanged(mNumActiveCalls, mNumHeldCalls, mCallState,
               mRingingAddress, RINGING_ADDRESS_TYPE, mRingingName, false);
   }

   /**
    * Sends the IDLE (call-ended) indicator to the AG.
    * Called for {@link #CALL_END_INDICATORS}.
    */
   private void dispatchCallEndIndicators(HeadsetService hs) {
       mNumActiveCalls = 0;
       mNumHeldCalls   = 0;
       mCallState      = CALL_STATE_IDLE;
       mRingingAddress = "";
       mRingingName    = null;
       hs.phoneStateChanged(mNumActiveCalls, mNumHeldCalls, mCallState,
               mRingingAddress, RINGING_ADDRESS_TYPE, mRingingName, false);
   }

   /**
    * Iterates the current HF call list to determine call direction and caller number,
    * updating {@link #isOutgoingCall} and {@link #mRingingName} accordingly.
    *
    * @param callsFromSlc the call list returned by {@link HeadsetClientService}
    * @return {@code true} if the list was processed (always), {@code false} if null
    */
   public boolean fetchCallDetailsToUpdate(List<BluetoothHeadsetClientCall> callsFromSlc) {
       Log.d(TAG, "fetchCallDetailsToUpdate()");
       if (callsFromSlc == null) {
           Log.w(TAG, "fetchCallDetailsToUpdate(): call list is null");
           return false;
       }
       for (BluetoothHeadsetClientCall call : callsFromSlc) {
           Log.d(TAG, "fetchCallDetailsToUpdate(): processing call state=" + call.getState());
           switch (call.getState()) {
               case CALL_STATE_ACTIVE, CALL_STATE_HELD -> {
                   // Capture direction and number for both active and held calls.
                   mRingingName   = call.getNumber();
                   isOutgoingCall = call.isOutgoing();
                   Log.d(TAG, "fetchCallDetailsToUpdate(): "
                           + (isOutgoingCall ? "outgoing" : "incoming")
                           + " call, number=" + mRingingName);
                   return true;
               }
               case CALL_STATE_DIALING, CALL_STATE_ALERTING, CALL_STATE_INCOMING -> {
                   // These states are driven by telephony directly — no fake needed.
                   Log.d(TAG, "fetchCallDetailsToUpdate(): "
                           + "dialing/alerting/incoming — no fake indicator required");
               }
               default -> {}
           }
       }
       return true;
     }

   /** Returns the currently active AG-side (HEADSET profile) remote device. */
   BluetoothDevice getAgActiveDevice() {
       Log.d(TAG, "getAgActiveDevice(): " + mActiveAGDevice);
       return mActiveAGDevice;
     }
}

