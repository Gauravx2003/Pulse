// Users and Roles & permissions (task 6.5, reference 11.1 and 11.2), and My profile. Backend: /api/v1/users (task 5.1).
export default {
  id: 'users',
  routes: [
    { path: '/users', name: 'users.home', component: () => import('./UsersView.vue'), meta: { screen: 'users' } },
    { path: '/roles', name: 'roles.home', component: () => import('./RolesView.vue'), meta: { screen: 'roles' } },
    // My profile (change tfs-live-connector 8.3): every signed-in user, outside the menu; linked from the shell and
    // from the alias notifications
    { path: '/profile', name: 'users.profile', component: () => import('./ProfileView.vue'), meta: { crumb: 'My profile' } },
  ],
};
