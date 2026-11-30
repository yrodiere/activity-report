package activityreport.providers;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class JiraActivityTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ACCOUNT_ID = "test-user";
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant END = Instant.parse("2026-01-02T00:00:00Z");
    private static final String EARLIER = "2026-01-01T10:00:00Z";
    private static final String LATER = "2026-01-01T11:00:00Z";

    @ParameterizedTest
    @ValueSource(strings = {
            "[{\"fieldId\":\"fixVersions\",\"field\":\"Fix Version\"}]",
            "[{\"fieldId\":\"labels\",\"field\":\"labels\"}]",
            "[{\"field\":\"Fix Version\",\"fieldtype\":\"jira\"},{\"field\":\"Labels\",\"fieldtype\":\"jira\"}]"
    })
    void ignoresUpdatesLimitedToFixVersionsOrLabels(String items) throws JsonProcessingException {
        final var issue = issue();
        addHistory(issue, EARLIER, items);

        assertThat(latestActivity(issue)).isNull();
    }

    @Test
    void retainsMixedUpdateAndUsesItsTimestamp() throws JsonProcessingException {
        final var issue = issue();
        addHistory(issue, EARLIER, """
                [
                  {"fieldId":"labels","field":"labels"},
                  {"fieldId":"status","field":"status"},
                  {"fieldId":"fixVersions","field":"Fix Version"}
                ]
                """);
        addHistory(issue, LATER, "[{\"fieldId\":\"labels\",\"field\":\"labels\"}]");

        assertThat(latestActivity(issue)).isEqualTo(Instant.parse(EARLIER));
    }

    @Test
    void preservesAnEarlierComment() throws JsonProcessingException {
        final var issue = issue();
        addActivity(issue.withObject("/fields/comment").withArray("comments"), EARLIER);
        addHistory(issue, LATER, "[{\"fieldId\":\"fixVersions\",\"field\":\"Fix Version\"}]");

        assertThat(latestActivity(issue)).isEqualTo(Instant.parse(EARLIER));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[{\"fieldId\":\"versions\",\"field\":\"Version\"}]",
            "[{\"fieldId\":\"customfield_10000\",\"field\":\"Labels\"}]",
            "[{\"field\":\"Fix Version\",\"fieldtype\":\"custom\"}]",
            "[{\"fieldId\":\"labels\"},{}]",
            "[]",
            "null"
    })
    void preservesOtherOrUnidentifiedChanges(String items) throws JsonProcessingException {
        final var issue = issue();
        addHistory(issue, EARLIER, items);

        assertThat(latestActivity(issue)).isEqualTo(Instant.parse(EARLIER));
    }

    private static ObjectNode issue() {
        final var issue = MAPPER.createObjectNode();
        issue.putObject("fields");
        return issue;
    }

    private static Instant latestActivity(ObjectNode issue) {
        return JiraProvider.findLatestUserActivity(issue, ACCOUNT_ID, START, END);
    }

    private static void addHistory(ObjectNode issue, String timestamp, String items) throws JsonProcessingException {
        addActivity(issue.withObject("/changelog").withArray("histories"), timestamp)
                .set("items", MAPPER.readTree(items));
    }

    private static ObjectNode addActivity(ArrayNode activities, String timestamp) {
        final var activity = activities.addObject().put("created", timestamp);
        activity.putObject("author").put("accountId", ACCOUNT_ID);
        return activity;
    }
}
