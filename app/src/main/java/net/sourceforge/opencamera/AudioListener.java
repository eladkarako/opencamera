package net.sourceforge.opencamera;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

import androidx.annotation.RequiresPermission;

import kotlinx.coroutines.Job;

/** Sets up a listener to listen for noise level.
 */
class AudioListener {
    private static final String TAG = "AudioListener";
    private volatile boolean is_running = true; // should be volatile, as used to communicate between threads
    private int buffer_size = -1;
    private AudioRecord ar; // modification to ar should always be synchronized (on AudioListener.this), as the ar can be released in the AudioListener's own coroutine
    private Job job;

    public interface AudioListenerCallback {
        void onAudio(int level);
    }

    /** Create a new AudioListener. The caller should call the start() method to start listening.
     */
    @RequiresPermission(android.Manifest.permission.RECORD_AUDIO)
    AudioListener(final AudioListenerCallback cb) {
        if( MyDebug.LOG )
            Log.d(TAG, "new AudioListener");
        final int sample_rate = 8000;
        int channel_config = AudioFormat.CHANNEL_IN_MONO;
        int audio_format = AudioFormat.ENCODING_PCM_16BIT;
        try {
            buffer_size = AudioRecord.getMinBufferSize(sample_rate, channel_config, audio_format);
            //buffer_size = -1; // test
            if( MyDebug.LOG )
                Log.d(TAG, "buffer_size: " + buffer_size);
            if( buffer_size <= 0 ) {
                if( MyDebug.LOG ) {
                    if( buffer_size == AudioRecord.ERROR )
                        Log.e(TAG, "getMinBufferSize returned ERROR");
                    else if( buffer_size == AudioRecord.ERROR_BAD_VALUE )
                        Log.e(TAG, "getMinBufferSize returned ERROR_BAD_VALUE");
                }
                return;
            }

            ar = new AudioRecord(MediaRecorder.AudioSource.MIC, sample_rate, channel_config, audio_format, buffer_size);
        }
        catch(Exception e) {
            MyDebug.logStackTrace(TAG, "failed to create audiorecord", e);
            return;
        }

        // check initialised
        synchronized(AudioListener.this) {
            if( ar.getState() == AudioRecord.STATE_INITIALIZED ) {
                if( MyDebug.LOG )
                    Log.d(TAG, "audiorecord is initialised");
            }
            else {
                Log.e(TAG, "audiorecord failed to initialise");
                ar.release();
                ar = null;
                return;
            }
        }

        final short[] buffer = new short[buffer_size];
        ar.startRecording();

        // n.b., not good practice to start work in constructors, so we require the caller to call start() instead
        final AudioRecord audio_record = ar;
        final Runnable listen_task = new Runnable() {
            @Override
            public void run() {
                while( is_running ) {
                    try {
                        int n_read = audio_record.read(buffer, 0, buffer_size);
                        if( n_read > 0 ) {
                            int average_noise = 0;
                            for(int i=0;i<n_read;i++){
                                int value = Math.abs(buffer[i]);
                                average_noise += value;
                            }
                            average_noise /= n_read;
                            cb.onAudio(average_noise);
                        }
                        else {
                            if( MyDebug.LOG ) {
                                Log.d(TAG, "n_read: " + n_read);
                                if( n_read == AudioRecord.ERROR_INVALID_OPERATION )
                                    Log.e(TAG, "read returned ERROR_INVALID_OPERATION");
                                else if( n_read == AudioRecord.ERROR_BAD_VALUE )
                                    Log.e(TAG, "read returned ERROR_BAD_VALUE");
                            }
                        }
                    }
                    catch(Exception e) {
                        MyDebug.logStackTrace(TAG, "failed to read from audiorecord", e);
                    }
                }
                if( MyDebug.LOG )
                    Log.d(TAG, "stopped running");
                synchronized(AudioListener.this) {
                    if( MyDebug.LOG )
                        Log.d(TAG, "release ar");
                    audio_record.release();
                    if( ar == audio_record ) {
                        ar = null;
                    }
                }
            }
        };
        // store the task; start() launches it on the IO dispatcher
        this.start_task = listen_task;
    }

    private Runnable start_task;

    /**
     * @return Whether the audio recorder was created successfully.
     */
    boolean status() {
        boolean ok;
        synchronized(AudioListener.this) {
            ok = ar != null;
        }
        return ok;
    }

    /** Start listening.
     */
    void start() {
        if( MyDebug.LOG )
            Log.d(TAG, "start");
        if( job == null && start_task != null ) {
            job = AppCoroutines.launchIO(start_task);
        }
    }
    
    /** Stop listening and release the resources.
     * @param wait_until_done If true, this method will block until the resource is freed.
     */
    void release(boolean wait_until_done) {
        if( MyDebug.LOG ) {
            Log.d(TAG, "release");
            Log.d(TAG, "wait_until_done: " + wait_until_done);
        }
        is_running = false;
        Job job_to_wait = job;
        job = null;
        start_task = null;
        if( wait_until_done ) {
            if( MyDebug.LOG )
                Log.d(TAG, "wait until audio listener is freed");
            AppCoroutines.joinBlocking(job_to_wait, 2000);
            // If the read did not return in time, make sure the recorder is still released.
            synchronized(AudioListener.this) {
                if( ar != null ) {
                    if( MyDebug.LOG )
                        Log.d(TAG, "forcing release of ar");
                    ar.release();
                    ar = null;
                }
            }
            if( MyDebug.LOG )
                Log.d(TAG, "audio listener is now freed");
        }
    }
}
