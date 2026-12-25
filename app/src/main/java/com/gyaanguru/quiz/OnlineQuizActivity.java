package com.gyaanguru.quiz;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Html;
import android.view.View;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import com.gyaanguru.quiz.data.QuestionBank;
import com.gyaanguru.quiz.model.Question;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class OnlineQuizActivity extends AppCompatActivity {

    // Open Trivia DB category IDs
    private static final int[] CAT_IDS  = {9,  17, 23, 21, 22, 18, 11, 20, 15};
    private static final String[] CATS  = {
        "General Knowledge", "Science & Nature", "History",
        "Sports", "Geography", "Computers", "Entertainment: Film",
        "Mythology", "Video Games"
    };
    private static final String[] DIFFS = {"easy", "medium", "hard"};

    // Sentinel returned by fetchQuestions (compared by identity) when Open Trivia DB
    // rate-limits us (HTTP 429 / response_code 5: one request per 5s per IP). Without
    // it, quickly re-tapping Start showed "Internet nahi hai" although the network is fine.
    private static final List<Question> RATE_LIMITED =
            Collections.unmodifiableList(new ArrayList<Question>());

    private Spinner spinnerCat, spinnerDiff;
    private Button btnStart;
    private ProgressBar loader;
    private TextView tvStatus;

    // Static holder so QuizActivity can read them
    public static List<Question> pendingOnlineQuestions = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_online_quiz);

        Toolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setTitle("Online Quiz");
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }

        spinnerCat  = findViewById(R.id.spinner_category);
        spinnerDiff = findViewById(R.id.spinner_difficulty);
        btnStart    = findViewById(R.id.btn_start);
        loader      = findViewById(R.id.loader);
        tvStatus    = findViewById(R.id.tv_status);

        ArrayAdapter<String> catAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, CATS);
        catAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinnerCat.setAdapter(catAdapter);

        ArrayAdapter<String> diffAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, DIFFS);
        diffAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinnerDiff.setAdapter(diffAdapter);

        btnStart.setOnClickListener(v -> fetchAndStart());
    }

    private void fetchAndStart() {
        int catPos  = spinnerCat.getSelectedItemPosition();
        int diffPos = spinnerDiff.getSelectedItemPosition();
        int catId   = CAT_IDS[catPos];
        String diff = DIFFS[diffPos];
        String catName = CATS[catPos];

        btnStart.setEnabled(false);
        loader.setVisibility(View.VISIBLE);
        tvStatus.setText("Questions fetch ho rahi hain...");

        String apiUrl = "https://opentdb.com/api.php?amount=15&category="
                + catId + "&difficulty=" + diff + "&type=multiple";

        ExecutorService executor = Executors.newSingleThreadExecutor();
        Handler handler = new Handler(Looper.getMainLooper());

        executor.execute(() -> {
            List<Question> fetched = fetchQuestions(apiUrl, catName);
            handler.post(() -> {
                // The fetch can take up to ~16s; if the user already backed out,
                // don't touch views or launch a quiz from a finished activity.
                if (isFinishing() || isDestroyed()) return;
                loader.setVisibility(View.GONE);
                btnStart.setEnabled(true);

                if (fetched == null) {
                    tvStatus.setText("❌ Internet nahi hai ya koi error hui. Offline quiz khelein.");
                    return;
                }
                if (fetched == RATE_LIMITED) {
                    tvStatus.setText("Bahut jaldi request ho gayi. Kuch second ruk kar dobara try karein.");
                    return;
                }
                if (fetched.isEmpty()) {
                    // The API answered fine but has too few questions for this
                    // category/difficulty - not a connectivity problem.
                    tvStatus.setText("Is category aur difficulty ke liye abhi questions available nahi hain. Koi aur choose karein.");
                    return;
                }

                // Clear the "Questions fetch ho rahi hain..." text; otherwise it is
                // still shown when the user comes back from the quiz via Back.
                tvStatus.setText("");
                pendingOnlineQuestions = fetched;
                Intent intent = new Intent(this, QuizActivity.class);
                intent.putExtra("category", "ONLINE:" + catName);
                startActivity(intent);
            });
        });
        executor.shutdown(); // the single submitted task still runs; this just stops the pool from leaking
    }

    private List<Question> fetchQuestions(String apiUrl, String catName) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(apiUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);

            if (conn.getResponseCode() == 429) return RATE_LIMITED;

            // try-with-resources so the stream is closed even if a read or the
            // JSON parse below throws (previously reader.close() was skipped).
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
            }

            JSONObject root = new JSONObject(sb.toString());
            int responseCode = root.getInt("response_code");
            // 1 = "no results": the API doesn't have enough questions for this
            // category/difficulty. Return an empty list (not null) so the UI
            // doesn't blame the user's internet connection for it.
            if (responseCode == 1) return new ArrayList<>();
            if (responseCode == 5) return RATE_LIMITED;
            if (responseCode != 0) return null;

            JSONArray results = root.getJSONArray("results");
            List<Question> list = new ArrayList<>();

            for (int i = 0; i < results.length(); i++) {
                JSONObject item = results.getJSONObject(i);
                String qText = decode(item.getString("question"));
                String correct = decode(item.getString("correct_answer"));

                JSONArray wrongArr = item.getJSONArray("incorrect_answers");
                List<String> opts = new ArrayList<>();
                opts.add(correct);
                for (int j = 0; j < wrongArr.length(); j++)
                    opts.add(decode(wrongArr.getString(j)));
                Collections.shuffle(opts);

                int correctIdx = opts.indexOf(correct);
                list.add(new Question(qText, opts.toArray(new String[0]), correctIdx, catName));
            }
            return list;

        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String decode(String html) {
        return Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY).toString();
    }

    @Override
    public boolean onSupportNavigateUp() {
        finish();
        return true;
    }
}
