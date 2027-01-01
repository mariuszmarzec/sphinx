package dev.mariusz.sphinx.domain

enum class PersonalTodoStatus {
    PENDING,
    COMPLETED,
    SNOOZED,
    ALL,
}

enum class PersonalTodoSort {
    DATE_DUE,
    DATE_CREATED,
}

enum class SlackSortDirection {
    ASC,
    DESC,
}

data class PersonalTodoListQuery(
    val status: PersonalTodoStatus = PersonalTodoStatus.ALL,
    val sortBy: PersonalTodoSort = PersonalTodoSort.DATE_DUE,
    val sortDirection: SlackSortDirection = SlackSortDirection.ASC,
    val pageSize: Int = 50,
    val cursor: String? = null,
) {
    init {
        require(pageSize in 1..50)
        require(cursor == null || cursor.isNotBlank())
    }
}

data class PersonalTodo(
    val id: String,
    val title: String?,
    val status: String,
    val dateCreated: Long?,
    val dateDue: Long?,
    val dateCompleted: Long?,
    val dateSnoozedUntil: Long?,
    val sourceType: String?,
    val channelId: String?,
    val messageTimestamp: String?,
    val fileId: String?,
    val permalink: String?,
)

data class PersonalTodoPage(
    val todos: List<PersonalTodo>,
    val isComplete: Boolean,
    val nextCursor: String?,
    val pagesFetched: Int,
)

data class SlackUserGroup(
    val id: String,
    val teamId: String?,
    val name: String,
    val description: String?,
    val handle: String?,
    val isDisabled: Boolean,
    val isExternal: Boolean?,
    val userCount: Int?,
    val memberIds: Set<String>?,
    val createdAt: Long?,
    val updatedAt: Long?,
)

data class SlackUserGroupListQuery(
    val includeDisabled: Boolean = false,
    val includeUsers: Boolean = false,
    val includeCount: Boolean = true,
)

data class SlackUserGroupPage(
    val groups: List<SlackUserGroup>,
    val isComplete: Boolean,
    val nextCursor: String?,
    val pagesFetched: Int,
)
