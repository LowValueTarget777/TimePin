"""Start the local-only TimePin QA model for Android acceptance tests.

Run python scripts/qa_model.py --port 28472. Connect an isolated instance via
TIMEPIN_AI_BASE_URL=http://127.0.0.1:28472 and TIMEPIN_AI_MODEL=fixture.
Pass the same modelUrl to instrumentation after setting up adb reverse.
"""

if __package__:
    from .android_model_fixture import main
else:
    from android_model_fixture import main


if __name__ == "__main__":
    main()
